import assert from 'node:assert/strict';
import { test } from 'node:test';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { get } from 'node:http';
import WebSocket from 'ws';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';
import { createBridge } from '../src/server.js';
import type { Config } from '../src/config.js';
import { IdentityStore } from '../src/identity.js';

async function fixture(timeout = 1000) {
  const dir = await mkdtemp(join(tmpdir(), 'phone-bridge-test-'));
  const config: Config = { host: '127.0.0.1', port: 0, publicUrl: 'http://127.0.0.1:8787',
    harnessToken: 'harness-test-identity-at-least-32-chars', stateFile: join(dir, 'state.json'), requestTimeoutMs: timeout, allowInsecureLan: false };
  const bridge = createBridge(config);
  const address = await bridge.listen();
  assert(address && typeof address !== 'string');
  const base = `http://127.0.0.1:${address.port}`;
  const auth = { authorization: `Bearer ${config.harnessToken}`, 'content-type': 'application/json' };
  const deviceId = randomUUID();
  const pair = async () => {
    const issued = await fetch(`${base}/admin/pair`, { method: 'POST', headers: auth });
    const { code } = await issued.json() as { code: string };
    const response = await fetch(`${base}/pair`, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ code, deviceId, label: 'Test phone' }) });
    assert.equal(response.status, 200);
    const identity = await response.json() as { token: string };
    return { ...identity, code };
  };
  const connect = async (token: string) => {
    const ws = new WebSocket(`${base.replace('http:', 'ws:')}/device`, { headers: { authorization: `Bearer ${token}` } });
    await once(ws, 'open');
    ws.send(JSON.stringify({ type: 'hello', protocol: 1, deviceId }));
    // The server has processed hello once a ping has made a round trip.
    ws.ping(); await once(ws, 'pong');
    return ws;
  };
  const call = (tool: string, args: unknown = {}) => fetch(`${base}/api/call`, { method: 'POST', headers: auth, body: JSON.stringify({ tool, args }) }).then(r => r.json()) as Promise<any>;
  return { bridge, base, auth, pair, connect, call, config, deviceId, async close() { await bridge.close(); await rm(dir, { recursive: true, force: true }); } };
}

test('one-time pairing survives restart, separates identities, and revokes an active phone', async () => {
  const f = await fixture();
  try {
    assert.equal((await fetch(`${f.base}/admin/pair`, { method: 'POST' })).status, 401);
    const identity = await f.pair();
    const persisted = await readFile(f.config.stateFile, 'utf8');
    assert(!persisted.includes(identity.token), 'raw device token must not be stored');
    const store = new IdentityStore(f.config.stateFile);
    assert(store.authenticate(identity.token));
    assert(!store.authenticate(f.config.harnessToken));
    assert.equal((await fetch(`${f.base}/pair`, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ code: identity.code, deviceId: f.deviceId, label: 'replay' }) })).status, 403);
    assert.equal((await fetch(`${f.base}/admin/status`, { headers: { authorization: `Bearer ${identity.token}` } })).status, 401);
    const ws = await f.connect(identity.token);
    const closed = once(ws, 'close');
    assert.equal((await fetch(`${f.base}/device/revoke`, { method: 'DELETE', headers: { authorization: `Bearer ${identity.token}` } })).status, 200);
    await closed;
    assert(!new IdentityStore(f.config.stateFile).authenticate(identity.token));
    const offline = await f.call('phone_status');
    assert.equal(offline.ok, true);
    assert.equal(offline.data.connected, false);
    assert.deepEqual(await f.call('phone_status', { compact: true }), { ok: true, data: { connected: false } });
  } finally { await f.close(); }
});

test('expired pairing codes and hostile browser origins are refused', async () => {
  const f = await fixture();
  try {
    const code = f.bridge.identities.createPairing(-1).code;
    assert.equal(f.bridge.identities.pair(code, f.deviceId, 'test'), null);
    assert.equal((await fetch(`${f.base}/admin/status`, { headers: { ...f.auth, origin: 'https://untrusted.example' } })).status, 403);
    const hostileHostStatus = await new Promise<number | undefined>((resolve, reject) => {
      get(`${f.base}/health`, { headers: { host: 'attacker.example' } }, res => { res.resume(); resolve(res.statusCode); }).on('error', reject);
    });
    assert.equal(hostileHostStatus, 403);
  } finally { await f.close(); }
});

test('real MCP client lists and calls phone tools, including image content', async () => {
  const f = await fixture();
  const client = new Client({ name: 'test-harness', version: '1' });
  try {
    const identity = await f.pair();
    const ws = await f.connect(identity.token);
    ws.on('message', raw => {
      const req = JSON.parse(raw.toString());
      if (req.type !== 'request') return;
      assert.equal(req.deviceId, f.deviceId);
      assert(req.expiresAt > req.issuedAt);
      const result = req.tool === 'phone_screenshot' ? { ok: true, data: { base64: 'iVBORw0KGgo=', mimeType: 'image/png' } } : { ok: true, data: { permissions: { location: false } } };
      ws.send(JSON.stringify({ type: 'result', id: req.id, deviceId: f.deviceId, result }));
    });
    await client.connect(new StreamableHTTPClientTransport(new URL(`${f.base}/mcp`), { requestInit: { headers: f.auth } }));
    const tools = await client.listTools();
    assert.equal(tools.tools.length, 21);
    assert.equal(tools.tools.find(tool => tool.name === 'phone_batch')?.annotations?.readOnlyHint, false);
    assert.equal(tools.tools.find(tool => tool.name === 'phone_gesture')?.annotations?.readOnlyHint, false);
    for (const name of ['phone_device_info', 'phone_apps', 'phone_notifications', 'phone_clipboard', 'phone_set_clipboard', 'phone_media']) {
      assert(tools.tools.some(tool => tool.name === name), `missing ${name}`);
    }
    assert(!tools.tools.some(t => /shell/i.test(t.name)));
    for (const name of ['phone_lock', 'phone_unlock']) {
      const tool = tools.tools.find(t => t.name === name);
      assert(tool, `missing ${name}`);
      assert.deepEqual(tool.inputSchema.properties, {});
      assert.equal(tool.inputSchema.additionalProperties, false);
      assert.equal(tool.annotations?.readOnlyHint, false);
      assert.equal(tool.annotations?.destructiveHint, true);
      assert.equal(tool.annotations?.idempotentHint, false);
    }
    const status = await client.callTool({ name: 'phone_status', arguments: {} });
    assert.equal(status.isError, false);
    const image = await client.callTool({ name: 'phone_screenshot', arguments: {} });
    assert.equal((image.content as any[])[0].type, 'image');
    assert(!JSON.parse((image.content as any[])[1].text).data.base64, 'metadata must not duplicate image bytes');
    const invalid = await client.callTool({ name: 'phone_tap', arguments: { packageName: 'com.example.app', x: 12 } });
    assert.equal(invalid.isError, true);
  } finally { await client.close(); await f.close(); }
});

test('disconnect fails in-flight actions and reconnect never replays them', async () => {
  const f = await fixture();
  try {
    const identity = await f.pair();
    const ws = await f.connect(identity.token);
    const request = once(ws, 'message');
    const pending = f.call('phone_input', { packageName: 'com.example.app', text: 'do not repeat' });
    await request;
    ws.terminate();
    const result = await pending;
    assert.equal(result.error.code, 'PHONE_OFFLINE');
    assert.equal(result.error.outcomeUnknown, true);
    const next = await f.connect(identity.token);
    let messages = 0;
    next.on('message', () => messages++);
    next.ping(); await once(next, 'pong');
    assert.equal(messages, 0);
  } finally { await f.close(); }
});

test('a drag is one continuous operation, never synthesized from separate tap/swipe calls', async () => {
  const f = await fixture();
  const client = new Client({ name: 'gesture-test', version: '1' });
  try {
    const ws = await f.connect((await f.pair()).token);
    const sent: unknown[] = [];
    ws.on('message', raw => {
      const request = JSON.parse(raw.toString());
      sent.push([request.tool, request.args]);
      ws.terminate();
    });
    await client.connect(new StreamableHTTPClientTransport(new URL(`${f.base}/mcp`), { requestInit: { headers: f.auth } }));
    const args = { packageName: 'com.example.app', path: [[20, 20], [20, 100], [70, 120]], holdMs: 700 };
    const result = await client.callTool({ name: 'phone_gesture', arguments: args });
    assert.equal(result.isError, true);
    assert.equal(JSON.parse((result.content as any[])[0].text).error.outcomeUnknown, true);
    assert.deepEqual(sent, [['phone_gesture', { ...args, durationMs: 400 }]]);
  } finally { await client.close(); await f.close(); }
});

test('HTTP and stdio send one batch under one deadline and surface the exact failed step', async () => {
  const f = await fixture(3000);
  const http = new Client({ name: 'batch-http', version: '1' });
  const stdio = new Client({ name: 'batch-stdio', version: '1' });
  try {
    const ws = await f.connect((await f.pair()).token);
    const configPath = join(f.config.stateFile, '..', 'config.json');
    await writeFile(configPath, JSON.stringify({ ...f.config, port: Number(new URL(f.base).port), publicUrl: f.base }));
    await http.connect(new StreamableHTTPClientTransport(new URL(`${f.base}/mcp`), { requestInit: { headers: f.auth } }));
    await stdio.connect(new StdioClientTransport({ command: process.execPath,
      args: ['--import', 'tsx', 'bridge/src/cli.ts', 'mcp', '--config', configPath] }));
    const calls: any[] = [];
    const args = { packageName: 'com.example.app', steps: [{ tool: 'phone_tap', args: { target: 'Submit' } },
      { tool: 'phone_ui', args: { query: 'Saved', waitMs: 500 } }, { tool: 'phone_back' }] };
    const failed = { code: 'UI_NOT_FOUND', message: 'Synthetic timeout' };
    const error = { ...failed, step: 2, results: [{ ok: true, data: { accepted: true } }, { ok: false, error: failed }] };
    ws.on('message', raw => {
      const req = JSON.parse(raw.toString());
      calls.push(req);
      ws.send(JSON.stringify({ type: 'result', id: req.id, deviceId: f.deviceId, result: { ok: false, error } }));
    });
    for (const client of [http, stdio]) {
      const reply = await client.callTool({ name: 'phone_batch', arguments: args });
      assert.equal(reply.isError, true);
      assert.deepEqual(JSON.parse((reply.content as any[])[0].text), { ok: false, error });
    }
    assert.equal(calls.length, 2);
    assert.notEqual(calls[0].id, calls[1].id);
    for (const req of calls) {
      assert.equal(req.tool, 'phone_batch');
      assert.equal(req.expiresAt - req.issuedAt, 3000);
      assert.deepEqual(req.args, { ...args, mode: 'sequence' });
    }
  } finally { await http.close(); await stdio.close(); await f.close(); }
});

test('invalid late steps, oversized batches and parallel writes never dispatch a valid prefix', async () => {
  const f = await fixture();
  try {
    const ws = await f.connect((await f.pair()).token);
    let sent = 0;
    ws.on('message', () => sent++);
    const tap = { tool: 'phone_tap', args: { packageName: 'com.example.app', x: 1, y: 2 } };
    const refused = await f.call('phone_batch', { steps: [tap, { tool: 'phone_tap', args: { x: 0 } }] });
    assert.equal(refused.error.code, 'INVALID_ARGUMENT');
    assert.equal(refused.error.step, 2);
    assert.match(refused.error.message, /steps\.1\.args/);
    assert.equal((await f.call('phone_batch', { mode: 'parallel', steps: [tap] })).error.code, 'INVALID_ARGUMENT');
    assert.equal((await f.call('phone_batch', { steps: [tap, { tool: 'phone_status', delayMs: 1000 }] })).error.code, 'INVALID_ARGUMENT');
    const large = await f.bridge.broker.call('phone_batch', { steps: Array(8).fill({
      tool: 'phone_set_clipboard', args: { text: 'x'.repeat(10000) },
    }) });
    assert(!large.ok);
    assert.equal(large.error.code, 'INVALID_ARGUMENT');
    ws.ping(); await once(ws, 'pong');
    assert.equal(sent, 0);
  } finally { await f.close(); }
});

test('closing an HTTP MCP batch cancels its single in-flight phone request', async () => {
  const f = await fixture(5000);
  try {
    const ws = await f.connect((await f.pair()).token);
    const controller = new AbortController();
    const request = once(ws, 'message', { signal: AbortSignal.timeout(2500) });
    const response = fetch(`${f.base}/mcp`, { method: 'POST',
      headers: { ...f.auth, accept: 'application/json, text/event-stream' }, signal: controller.signal,
      body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'phone_batch',
        arguments: { steps: [{ tool: 'phone_status' }, { tool: 'phone_key', args: { key: 'TAB' } }] } } }) });
    const [raw] = await request;
    const cancel = once(ws, 'message', { signal: AbortSignal.timeout(2500) });
    controller.abort();
    await assert.rejects(response, { name: 'AbortError' });
    assert.deepEqual(JSON.parse((await cancel)[0].toString()), { type: 'cancel', id: JSON.parse(raw.toString()).id });
  } finally { await f.close(); }
});

test('parallel reads retain order and status detail, malformed action receipts are uncertain', async () => {
  const f = await fixture();
  try {
    const ws = await f.connect((await f.pair()).token);
    const device = { ok: true, data: { model: 'demo' } };
    const status = { ok: true, data: { connected: true } };
    let response: unknown = { ok: true, data: { results: [device, status] } };
    ws.on('message', raw => {
      const req = JSON.parse(raw.toString());
      ws.send(JSON.stringify({ type: 'result', deviceId: f.deviceId, id: req.id, result: response }));
    });
    const reads = { mode: 'parallel', steps: [{ tool: 'phone_device_info' }, { tool: 'phone_status', args: { compact: false } }] };
    const result = await f.call('phone_batch', reads);
    assert.equal(result.ok, true);
    assert.deepEqual(result.data.results[0], device);
    assert(result.data.results[1].data.bridge.supportedTools.includes('phone_batch'));
    const refused = { code: 'CAPABILITY_DENIED', message: 'Synthetic refusal' };
    response = { ok: false, error: { ...refused, step: 1, results: [{ ok: false, error: refused }, status] } };
    const partial = await f.call('phone_batch', reads);
    assert.equal(partial.error.code, 'CAPABILITY_DENIED');
    assert.equal(partial.error.results.length, 2);
    assert(!partial.error.outcomeUnknown);
    const sequence = { steps: [{ tool: 'phone_key', args: { key: 'BACK' } }, { tool: 'phone_status' }] };
    for (response of [{ ok: true, data: { results: [status] } }, { ok: true, data: { results: [device, { ok: false, error: refused }] } },
      { ok: false, error: { ...refused, step: 1, results: [{ ok: false, error: refused }, status] } }]) {
      const failed = await f.call('phone_batch', sequence);
      assert.equal(failed.error.code, 'BRIDGE_PROTOCOL_ERROR');
      assert.equal(failed.error.outcomeUnknown, true);
    }
  } finally { await f.close(); }
});

test('only interrupted batches with actions are uncertain and reconnect cannot replay either kind', async () => {
  const f = await fixture();
  try {
    const identity = await f.pair();
    const ws = await f.connect(identity.token);
    const read = { steps: [{ tool: 'phone_status' }] };
    const write = { steps: [{ tool: 'phone_key', args: { key: 'TAB' } }] };
    for (const args of [read, write]) {
      const abort = new AbortController();
      const request = once(ws, 'message');
      const pending = f.bridge.broker.call('phone_batch', args, abort.signal);
      const [raw] = await request;
      const cancel = once(ws, 'message');
      abort.abort();
      const result = await pending;
      assert(!result.ok);
      assert.equal(result.error.code, 'CANCELLED');
      assert.equal(result.error.outcomeUnknown, args === write ? true : undefined);
      assert.deepEqual(JSON.parse((await cancel)[0].toString()), { type: 'cancel', id: JSON.parse(raw.toString()).id });
    }
    const request = once(ws, 'message');
    const pending = f.call('phone_batch', write);
    await request;
    ws.terminate();
    assert.equal((await pending).error.outcomeUnknown, true);
    const next = await f.connect(identity.token);
    let sent = 0;
    next.on('message', () => sent++);
    next.ping(); await once(next, 'pong');
    assert.equal(sent, 0);
  } finally { await f.close(); }
});

for (const tool of ['phone_lock', 'phone_unlock'] as const) {
test(`${tool} rejects extra parameters and forwards only an empty command`, async () => {
  const f = await fixture();
  try {
    const identity = await f.pair();
    const ws = await f.connect(identity.token);
    const incoming: any[] = [];
    ws.on('message', raw => incoming.push(JSON.parse(raw.toString())));
    for (const args of [{ pin: 'synthetic-pin' }, { password: 'synthetic-password' }, { pattern: 'synthetic-pattern' },
      { text: 'synthetic-text' }, { key: 'POWER' }, { packageName: 'com.example.app' }]) {
      assert.equal((await f.call(tool, args)).error.code, 'INVALID_ARGUMENT');
    }
    ws.ping(); await once(ws, 'pong');
    assert.equal(incoming.length, 0, 'invalid credential-bearing commands must not reach the phone');
    const request = once(ws, 'message');
    const pending = f.call(tool);
    const [raw] = await request;
    const message = JSON.parse(raw.toString());
    assert.equal(message.tool, tool);
    assert.deepEqual(message.args, {});
    const data = tool === 'phone_lock' ? { accepted: true, alreadyLocked: false, path: 'accessibility' }
      : { unlocked: true, path: 'local_credential' };
    ws.send(JSON.stringify({ type: 'result', id: message.id, deviceId: f.deviceId, result: { ok: true, data } }));
    assert.deepEqual((await pending).data, data);
  } finally { await f.close(); }
});

test(`${tool} disconnect and cancellation are uncertain operations and never replay`, async () => {
  const f = await fixture();
  try {
    const identity = await f.pair();
    const ws = await f.connect(identity.token);
    const request = once(ws, 'message');
    const pending = f.call(tool);
    await request;
    ws.terminate();
    const result = await pending;
    assert.equal(result.error.code, 'PHONE_OFFLINE');
    assert.equal(result.error.outcomeUnknown, true);
    const next = await f.connect(identity.token);
    const incoming: any[] = [];
    next.on('message', raw => incoming.push(JSON.parse(raw.toString())));
    next.ping(); await once(next, 'pong');
    assert.equal(incoming.length, 0);

    const controller = new AbortController();
    const dispatched = once(next, 'message');
    const cancelled = f.bridge.broker.call(tool, {}, controller.signal);
    const [raw] = await dispatched;
    controller.abort();
    const cancellation = await cancelled;
    assert.equal(cancellation.ok, false);
    if (cancellation.ok) throw new Error(`Cancelled ${tool} succeeded`);
    assert.equal(cancellation.error.code, 'CANCELLED');
    assert.equal(cancellation.error.outcomeUnknown, true);
    next.ping(); await once(next, 'pong');
    assert.equal(incoming[1].type, 'cancel');
    assert.equal(incoming[1].id, JSON.parse(raw.toString()).id);
  } finally { await f.close(); }
});
}

test('deadline sends cancellation and late results cannot resolve another request', async () => {
  const f = await fixture(80);
  try {
    const identity = await f.pair();
    const ws = await f.connect(identity.token);
    const incoming: any[] = [];
    ws.on('message', raw => incoming.push(JSON.parse(raw.toString())));
    const result = await f.call('phone_tap', { packageName: 'com.example.app', x: 1, y: 2 });
    assert.equal(result.error.code, 'TIMEOUT');
    assert.equal(result.error.outcomeUnknown, true);
    ws.ping(); await once(ws, 'pong');
    assert.equal(incoming[1].type, 'cancel');
    assert.equal(incoming[1].id, incoming[0].id);
    ws.send(JSON.stringify({ type: 'result', id: incoming[0].id, deviceId: f.deviceId, result: { ok: true, data: 'late' } }));
    const next = f.call('phone_status');
    const [raw] = await once(ws, 'message');
    const request = JSON.parse(raw.toString());
    ws.send(JSON.stringify({ type: 'result', id: request.id, deviceId: f.deviceId, result: { ok: false, error: { code: 'PAUSED', message: 'User paused all access' } } }));
    assert.equal((await next).error.code, 'PAUSED');
  } finally { await f.close(); }
});

test('stdio CLI forwards MCP calls to the running authenticated bridge', async () => {
  const f = await fixture();
  const client = new Client({ name: 'stdio-harness', version: '1' });
  const configPath = join(f.config.stateFile, '..', 'config.json');
  try {
    await writeFile(configPath, JSON.stringify({ ...f.config, port: Number(new URL(f.base).port), publicUrl: f.base }));
    await client.connect(new StdioClientTransport({ command: process.execPath,
      args: ['--import', 'tsx', 'bridge/src/cli.ts', 'mcp', '--config', configPath] }));
    assert.equal((await client.listTools()).tools.length, 21);
    const result = await client.callTool({ name: 'phone_status', arguments: {} });
    assert.equal(result.isError, false);
    const offline = JSON.parse((result.content as any[])[0].text);
    assert.equal(offline.ok, true);
    assert.equal(offline.data.connected, false);
  } finally { await client.close(); await f.close(); }
});
