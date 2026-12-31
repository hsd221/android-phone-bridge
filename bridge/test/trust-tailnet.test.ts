import assert from 'node:assert/strict';
import { test } from 'node:test';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { networkInterfaces } from 'node:os';
import { createBridge, harnessAuthorized, isLoopbackIp, isTailnetIp } from '../src/server.js';
import { initConfig, loadConfig, type Config } from '../src/config.js';

const token = 'trust-tailnet-test-harness-token-32chars';

test('tailnet address detection covers the Tailscale IPv4 and IPv6 ranges only', () => {
  for (const ip of ['100.64.0.1', '100.109.178.80', '100.127.255.254', '::ffff:100.100.1.2',
    'fd7a:115c:a1e0::1', 'FD7A:115C:A1E0:0:1:2:3:4']) {
    assert.equal(isTailnetIp(ip), true, ip);
  }
  for (const ip of ['100.63.0.1', '100.128.0.1', '192.168.1.2', '10.0.0.5', '127.0.0.1',
    'fd7a:115c:a1e1::1', '::1', '', undefined]) {
    assert.equal(isTailnetIp(ip), false, String(ip));
  }
  assert.equal(isLoopbackIp('127.0.0.1'), true);
  assert.equal(isLoopbackIp('::ffff:127.0.0.1'), true);
  assert.equal(isLoopbackIp('100.109.178.80'), false);
});

test('trustTailnet authorizes tool calls from the tailnet, never admin, never loopback', () => {
  const config = { harnessToken: token, trustTailnet: true };
  // Tool endpoints (allowTailnet) accept tailnet membership instead of the token.
  assert.equal(harnessAuthorized(config, '100.109.178.80', '', true), true);
  assert.equal(harnessAuthorized(config, 'fd7a:115c:a1e0::9', 'wrong', true), true);
  // Admin endpoints always require the token, even from the tailnet.
  assert.equal(harnessAuthorized(config, '100.109.178.80', '', false), false);
  assert.equal(harnessAuthorized(config, '100.109.178.80', token, false), true);
  // Loopback and LAN sources get no trust; the token still works.
  assert.equal(harnessAuthorized(config, '127.0.0.1', '', true), false);
  assert.equal(harnessAuthorized(config, '192.168.1.2', '', true), false);
  assert.equal(harnessAuthorized(config, '192.168.1.2', token, true), true);
  // With the option off, tailnet membership alone never authorizes.
  const off = { harnessToken: token, trustTailnet: false };
  assert.equal(harnessAuthorized(off, '100.109.178.80', '', true), false);
  assert.equal(harnessAuthorized(off, '100.109.178.80', token, true), true);
});

test('trustTailnet defaults off and cannot be combined with behindProxy', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'phone-bridge-tailnet-'));
  try {
    const path = join(dir, 'config.json');
    initConfig(path);
    assert.equal(loadConfig(path).trustTailnet, false);
    const config = loadConfig(path);
    await writeFile(path, JSON.stringify({ ...config, trustTailnet: true, behindProxy: true,
      publicUrl: 'https://bridge.example.com' }));
    assert.throws(() => loadConfig(path), /trustTailnet/);
    await writeFile(path, JSON.stringify({ ...config, trustTailnet: true,
      host: '0.0.0.0', publicUrl: 'http://100.109.178.80:8787', allowInsecureLan: true }));
    assert.equal(loadConfig(path).trustTailnet, true);
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test('with trustTailnet, loopback still needs the token and other sources are refused', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'phone-bridge-tailnet-'));
  const config: Config = { host: '0.0.0.0', port: 0, publicUrl: 'http://100.109.178.80:8787',
    harnessToken: token, stateFile: join(dir, 'state.json'), requestTimeoutMs: 1000,
    allowInsecureLan: true, trustTailnet: true };
  const bridge = createBridge(config);
  try {
    const address = await bridge.listen();
    assert(address && typeof address !== 'string');
    const base = `http://127.0.0.1:${address.port}`;
    const json = { 'content-type': 'application/json' };
    // Health is reachable from loopback; tool and admin calls still need the token there.
    assert.equal((await fetch(`${base}/health`)).status, 200);
    assert.equal((await fetch(`${base}/api/call`, { method: 'POST', headers: json,
      body: JSON.stringify({ tool: 'phone_status', args: {} }) })).status, 401);
    assert.equal((await fetch(`${base}/admin/status`)).status, 401);
    assert.equal((await fetch(`${base}/admin/status`,
      { headers: { authorization: `Bearer ${token}` } })).status, 200);
    // A non-loopback, non-tailnet source is refused before routing or auth.
    const lan = Object.values(networkInterfaces()).flat()
      .find(entry => entry && entry.family === 'IPv4' && !entry.internal);
    if (lan) {
      const refused = await fetch(`http://${lan.address}:${address.port}/health`);
      assert.equal(refused.status, 403);
      assert.match((await refused.json() as { error: string }).error, /Source address/);
    }
  } finally {
    await bridge.close();
    await rm(dir, { recursive: true, force: true });
  }
});
