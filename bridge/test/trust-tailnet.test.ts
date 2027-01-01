import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { test } from 'node:test';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import os, { tmpdir } from 'node:os';
import { join } from 'node:path';
import { request } from 'node:http';
import { promisify } from 'node:util';
import { createBridge, harnessAuthorized, isLoopbackIp, isTailnetIp, isTrustedTailnetPeer } from '../src/server.js';
import { initConfig, loadConfig, type Config } from '../src/config.js';

const token = 'trust-tailnet-test-harness-token-32chars';
const peer = '100.109.178.80';
const bridgeIp = '100.64.0.2';
const peerV6 = 'fd7a:115c:a1e0::9';
const expandedV6 = 'FD7A:115C:A1E0:0000:0000:0000:0000:0009';

test('tailnet address detection covers the Tailscale IPv4 and IPv6 ranges only', () => {
  for (const ip of ['100.64.0.0', '100.64.0.1', peer, '100.127.255.254', '100.127.255.255',
    '::ffff:100.100.1.2', '::FFFF:100.100.1.2', '::ffff:6440:1', 'fd7a:115c:a1e0::1', 'FD7A:115C:A1E0:0:1:2:3:4']) {
    assert.equal(isTailnetIp(ip), true, ip);
  }
  for (const ip of ['100.63.0.1', '100.128.0.1', '100.64.999.1', '100.64.1.999',
    '192.168.1.2', '10.0.0.5', '127.0.0.1', 'fd7a:115c:a1e1::1', '::1', '', undefined]) {
    assert.equal(isTailnetIp(ip), false, String(ip));
  }
  assert.equal(isLoopbackIp('127.0.0.1'), true);
  assert.equal(isLoopbackIp('::ffff:127.0.0.1'), true);
  assert.equal(isLoopbackIp(peer), false);
});

test('only literal tailnet IPs are accepted in the peer allowlist', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'phone-bridge-tailnet-'));
  try {
    const path = join(dir, 'config.json');
    for (const invalid of ['fd7a:115c:a1e0::/48', 'fd7a:115c:a1e0:bad-ip', 'fd7a:115c:a1e0::1%tun0',
      '100.064.000.001', '100.64.0.1/32', '::ffff:100.064.0.1', '::ffff:fd7a:115c:a1e0::9']) {
      assert.equal(isTailnetIp(invalid), false, invalid);
      await writeFile(path, JSON.stringify({ publicUrl: 'http://127.0.0.1:8787', harnessToken: token,
        trustTailnet: true, trustTailnetPeers: [peer, invalid] }));
      assert.throws(() => loadConfig(path), (error: Error) => {
        assert.match(error.message, /trustTailnetPeers\[1\].*not a tailnet address/);
        assert(!error.message.includes(invalid));
        return true;
      });
    }
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test('equivalent peer and local addresses compare by IP value', t => {
  t.mock.method(os, 'networkInterfaces', () => ({ tun0: [{ address: expandedV6 }, { address: '100.64.0.1' }] }));
  for (const [listed, remote] of [[expandedV6, peerV6], [peerV6, expandedV6],
    ['100.64.0.1', '::ffff:6440:1'], ['0:0:0:0:0:ffff:6440:1', '100.64.0.1']] as const) {
    const config = { trustTailnet: true, trustTailnetPeers: [listed] };
    assert.equal(isTrustedTailnetPeer(config, remote, new Set()), true, listed);
    assert.equal(isTrustedTailnetPeer(config, remote, new Set([listed])), false, listed);
    assert.equal(isTrustedTailnetPeer(config, remote), false, listed);
    assert.equal(isTrustedTailnetPeer(config, 'fd7a:115c:a1e0::a', new Set()), false);
  }
});

test('the configured Bridge IP stays local even if interface enumeration misses it', () => {
  const config = { harnessToken: token, trustTailnet: true, trustTailnetPeers: [bridgeIp, expandedV6, peer],
    host: bridgeIp, publicUrl: `http://[${peerV6}]:8787` };
  const incomplete = new Set(['127.0.0.1', '::1']);
  for (const self of [`::ffff:${bridgeIp}`, expandedV6]) {
    assert.equal(harnessAuthorized(config, self, '', true, incomplete), false);
    assert.equal(harnessAuthorized(config, self, token, true, incomplete), true);
  }
  assert.equal(harnessAuthorized(config, peer, '', true, incomplete), true);
});

test('denied interface enumeration disables peer trust while preserving token auth', t => {
  const config = { harnessToken: token, trustTailnet: true, trustTailnetPeers: [peer] };
  const warning = t.mock.method(process, 'emitWarning', () => undefined);
  t.mock.method(os, 'networkInterfaces', () => { throw Object.assign(new Error('denied'), { code: 'EACCES' }); });
  assert.equal(harnessAuthorized(config, peer, '', true), false);
  assert.equal(harnessAuthorized(config, peer, token, true), true);
  assert.equal(warning.mock.callCount(), 1);
  assert.match(String(warning.mock.calls[0]?.arguments[0]), /EACCES/);
});

test('only an allowlisted peer is trusted; range, self and loopback are not', () => {
  const config = { harnessToken: token, trustTailnet: true, trustTailnetPeers: [peer, 'fd7a:115c:a1e0::9'] };
  const own = new Set(['127.0.0.1', '::1', '100.100.1.2']);
  // Tool endpoints (allowTailnet) accept an allowlisted peer instead of the token.
  assert.equal(harnessAuthorized(config, peer, '', true, own), true);
  assert.equal(harnessAuthorized(config, `::ffff:${peer}`, 'wrong', true, own), true);
  assert.equal(harnessAuthorized(config, 'FD7A:115C:A1E0::9', '', true, own), true);
  // A tailnet-range address that is not allowlisted gets no trust:
  // 100.64.0.0/10 overlaps carrier CGNAT and other VPNs.
  assert.equal(harnessAuthorized(config, '100.64.0.7', '', true, own), false);
  assert.equal(harnessAuthorized(config, '100.64.0.7', token, true, own), true);
  // The Bridge's own address is excluded even when allowlisted, closing the
  // local-app-via-lo self-access path.
  const selfListed = { ...config, trustTailnetPeers: [...config.trustTailnetPeers, '100.100.1.2'] };
  assert.equal(isTrustedTailnetPeer(selfListed, '100.100.1.2', own), false);
  assert.equal(harnessAuthorized(selfListed, '100.100.1.2', '', true, own), false);
  assert.equal(harnessAuthorized(selfListed, '100.100.1.2', token, true, own), true);
  // Admin endpoints always require the token, even from an allowlisted peer.
  assert.equal(harnessAuthorized(config, peer, '', false, own), false);
  assert.equal(harnessAuthorized(config, peer, token, false, own), true);
  // Loopback and LAN sources get no trust; the token still works.
  assert.equal(harnessAuthorized(config, '127.0.0.1', '', true, own), false);
  assert.equal(harnessAuthorized(config, '192.168.1.2', '', true, own), false);
  assert.equal(harnessAuthorized(config, '192.168.1.2', token, true, own), true);
  // With the option off, an allowlisted peer alone never authorizes.
  const off = { harnessToken: token, trustTailnet: false, trustTailnetPeers: [peer] };
  assert.equal(harnessAuthorized(off, peer, '', true, own), false);
  assert.equal(harnessAuthorized(off, peer, token, true, own), true);
});

test('trustTailnet defaults off, fails closed without peers, rejects behindProxy', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'phone-bridge-tailnet-'));
  try {
    const path = join(dir, 'config.json');
    initConfig(path);
    assert.equal(loadConfig(path).trustTailnet, false);
    const config = loadConfig(path);
    // Empty allowlist with the flag on is a config error, never trust-all.
    await writeFile(path, JSON.stringify({ ...config, trustTailnet: true, trustTailnetPeers: [],
      host: '0.0.0.0', publicUrl: `http://${bridgeIp}:8787`, allowInsecureLan: true }));
    assert.throws(() => loadConfig(path), /trustTailnetPeers/);
    // A non-tailnet peer entry is rejected.
    await writeFile(path, JSON.stringify({ ...config, trustTailnet: true, trustTailnetPeers: ['192.168.1.2'],
      host: '0.0.0.0', publicUrl: `http://${bridgeIp}:8787`, allowInsecureLan: true }));
    assert.throws(() => loadConfig(path), /not a tailnet address/);
    await writeFile(path, JSON.stringify({ ...config, trustTailnet: true, trustTailnetPeers: [peer],
      behindProxy: true, publicUrl: 'https://bridge.example.com' }));
    assert.throws(() => loadConfig(path), /behindProxy/);
    await writeFile(path, JSON.stringify({ ...config, trustTailnet: true, trustTailnetPeers: [peer],
      host: '0.0.0.0', publicUrl: `http://${bridgeIp}:8787`, allowInsecureLan: true }));
    assert.deepEqual(loadConfig(path).trustTailnetPeers, [peer]);
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test('init --trust-tailnet path requires and records peers', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'phone-bridge-tailnet-'));
  try {
    const base = { host: '0.0.0.0', publicUrl: `http://${bridgeIp}:8787`, allowInsecureLan: true };
    assert.throws(() => initConfig(join(dir, 'a.json'), { ...base, trustTailnet: true }),
      /trustTailnetPeers/);
    const path = join(dir, 'b.json');
    initConfig(path, { ...base, trustTailnet: true, trustTailnetPeers: [peer] });
    const config = loadConfig(path);
    assert.equal(config.trustTailnet, true);
    assert.deepEqual(config.trustTailnetPeers, [peer]);
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test('CLI init parses repeated tailnet peers, requires peers and keeps the flags init-only', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'phone-bridge-tailnet-cli-'));
  const path = join(dir, 'config.json');
  const run = promisify(execFile);
  const cli = (command: string, config: string, ...args: string[]) => run(process.execPath,
    ['--import', 'tsx', 'bridge/src/cli.ts', command, '--config', config, ...args], { timeout: 15000 });
  try {
    await assert.rejects(cli('init', path, '--trust-tailnet'), /trustTailnetPeers/);
    await assert.rejects(cli('status', path, '--trust-tailnet'), /apply to init only/);
    await assert.rejects(cli('status', path, '--trust-tailnet-peer', peer), /apply to init only/);
    await cli('init', path, '--trust-tailnet', '--trust-tailnet-peer', peer, '--trust-tailnet-peer', expandedV6);
    const config = loadConfig(path);
    assert.equal(config.trustTailnet, true);
    assert.deepEqual(config.trustTailnetPeers, [peer, expandedV6]);
    const implicit = join(dir, 'implicit.json');
    await cli('init', implicit, '--trust-tailnet-peer', peer);
    assert.equal(loadConfig(implicit).trustTailnet, true);
    assert.deepEqual(loadConfig(implicit).trustTailnetPeers, [peer]);
  } finally { await rm(dir, { recursive: true, force: true }); }
});

function upgradeStatus(host: string, port: number,
  { path = '/device', ...headers }: { path?: string; host?: string; origin?: string } = {}): Promise<number> {
  return new Promise((resolve, reject) => {
    const req = request({ host, port, path, signal: AbortSignal.timeout(2000), headers: {
      connection: 'Upgrade', upgrade: 'websocket',
      'sec-websocket-key': 'dGhlIHNhbXBsZSBub25jZQ==', 'sec-websocket-version': '13',
      host: `${bridgeIp}:8787`, ...headers,
    } });
    req.on('upgrade', res => { res.socket?.destroy(); resolve(res.statusCode ?? 0); });
    req.on('response', res => { res.resume(); resolve(res.statusCode ?? 0); });
    req.on('error', reject);
    req.end();
  });
}

test('with trustTailnet, loopback still needs the token and other sources are refused', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'phone-bridge-tailnet-'));
  const config: Config = { host: '0.0.0.0', port: 0, publicUrl: `http://${bridgeIp}:8787`,
    harnessToken: token, stateFile: join(dir, 'state.json'), requestTimeoutMs: 1000,
    allowInsecureLan: true, trustTailnet: true, trustTailnetPeers: [peer] };
  const bridge = createBridge(config);
  try {
    const address = await bridge.listen();
    assert(address && typeof address !== 'string');
    const base = `http://127.0.0.1:${address.port}`;
    const json = { 'content-type': 'application/json' };
    // Health is reachable from loopback; tool, MCP and admin calls still
    // need the token there (loopback is never an allowlisted peer).
    assert.equal((await fetch(`${base}/health`)).status, 200);
    assert.equal((await fetch(`${base}/api/call`, { method: 'POST', headers: json,
      body: JSON.stringify({ tool: 'phone_status', args: {} }) })).status, 401);
    assert.equal((await fetch(`${base}/mcp`, { method: 'POST', headers: json,
      body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/list' }) })).status, 401);
    assert.equal((await fetch(`${base}/admin/status`)).status, 401);
    assert.equal((await fetch(`${base}/admin/status`,
      { headers: { authorization: `Bearer ${token}` } })).status, 200);
    // Device WebSocket: bad credential from an allowed source is 401.
    assert.equal(await upgradeStatus('127.0.0.1', address.port), 401);
    assert.equal(await upgradeStatus('127.0.0.1', address.port, { origin: config.publicUrl }), 401);
    assert.equal(await upgradeStatus('127.0.0.1', address.port, { host: 'other.invalid' }), 403);
    assert.equal(await upgradeStatus('127.0.0.1', address.port, { origin: 'https://other.invalid' }), 403);
    assert.equal(await upgradeStatus('127.0.0.1', address.port, { path: '/other' }), 403);
    // A non-loopback, non-tailnet source is refused 403 before routing or
    // auth, on HTTP and on WebSocket upgrade. Try every external IPv4
    // interface rather than assuming the first one is reachable.
    const candidates = Object.values(os.networkInterfaces()).flat()
      .filter(entry => entry && entry.family === 'IPv4' && !entry.internal && !isTailnetIp(entry.address))
      .map(entry => entry!.address);
    let refused = 0;
    for (const host of candidates) {
      let res: Response;
      try {
        res = await fetch(`http://${host}:${address.port}/health`,
          { signal: AbortSignal.timeout(2000) });
      } catch (error) {
        // Unreachable interface (e.g. a down bridge): not evidence either way.
        if (error instanceof TypeError || (error instanceof DOMException && error.name === 'TimeoutError')) continue;
        throw error;
      }
      assert.equal(res.status, 403);
      assert.match((await res.json() as { error: string }).error, /Source address/);
      assert.equal(await upgradeStatus(host, address.port), 403);
      refused++;
    }
    if (candidates.length) assert(refused > 0, 'no external interface answered');
  } finally {
    await bridge.close();
    await rm(dir, { recursive: true, force: true });
  }
});
