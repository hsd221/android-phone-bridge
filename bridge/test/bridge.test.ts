import assert from 'node:assert/strict';
import { test } from 'node:test';
import { mkdir, mkdtemp, readdir, readFile, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createHash, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { get } from 'node:http';
import WebSocket from 'ws';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';
import { createBridge } from '../src/server.js';
import type { Config } from '../src/config.js';
import { IdentityStore } from '../src/identity.js';

async function fixture(timeout = 1000, files?: { maxFileBytes?: number }, defaultImageBytes?: number) {
  const dir = await mkdtemp(join(tmpdir(), 'phone-bridge-test-'));
  const transferDir = join(dir, 'transfers');
  if (files) await mkdir(transferDir);
  const config: Config = { host: '127.0.0.1', port: 0, publicUrl: 'http://127.0.0.1:8787',
    ...(files && { transferDir, ...files }),
    ...(defaultImageBytes !== undefined && { defaultImageBytes }),
    harnessToken: 'harness-test-identity-at-least-32-chars', stateFile: join(dir, 'state.json'), requestTimeoutMs: timeout, allowInsecureLan: false, trustTailnet: false };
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
  return { bridge, base, auth, pair, connect, call, config, deviceId, transferDir,
    async close() { await bridge.close(); await rm(dir, { recursive: true, force: true }); } };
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

test('a new WebSocket still checks the paired device and rejects malformed action receipts', { timeout: 10000 }, async () => {
  const f = await fixture(3000);
  try {
    const { token } = await f.pair();
    for (const invalid of [{ deviceId: randomUUID() }, { extra: true }, { result: { ok: true, extra: true } }]) {
      const ws = await f.connect(token);
      const action = f.call('phone_tap', { packageName: 'com.example.app', x: 10, y: 20 });
      const [raw] = await once(ws, 'message');
      const { id } = JSON.parse(raw.toString());
      const closed = once(ws, 'close');
      ws.send(JSON.stringify({ type: 'result', id, deviceId: f.deviceId, result: { ok: true, data: { accepted: true } }, ...invalid }));
      assert.equal((await closed)[0], 1008);
      const reply = await action;
      assert.equal(reply.ok, false);
      assert.equal(reply.error.outcomeUnknown, true);
    }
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
      if (req.tool === 'phone_screenshot') assert.deepEqual(req.args, { maxDimension: 1080 });
      if (req.tool === 'phone_media_read') assert.equal(req.args.maxBytes, 1048576);
      const data = req.tool === 'phone_screenshot' || req.tool === 'phone_media_read'
        ? { uri: req.args.uri, base64: 'iVBORw0KGgo=', mimeType: 'image/png' } : { permissions: { location: false } };
      const result = { ok: true, data };
      ws.send(JSON.stringify({ type: 'result', id: req.id, deviceId: f.deviceId, result }));
    });
    await client.connect(new StreamableHTTPClientTransport(new URL(`${f.base}/mcp`), { requestInit: { headers: f.auth } }));
    const tools = await client.listTools();
    assert.equal(tools.tools.length, 23);
    assert.equal(tools.tools.find(tool => tool.name === 'phone_file_list')?.annotations?.readOnlyHint, true);
    assert.equal(tools.tools.find(tool => tool.name === 'phone_file_transfer')?.annotations?.readOnlyHint, false);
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
    const media = await client.callTool({ name: 'phone_media_read', arguments: { uri: 'content://media/external/images/media/5' } });
    assert.equal(media.isError, false);
    const invalid = await client.callTool({ name: 'phone_tap', arguments: { packageName: 'com.example.app', x: 12 } });
    assert.equal(invalid.isError, true);
  } finally { await client.close(); await f.close(); }
});

test('HTTP and stdio default to compact reads while direct calls keep full results', async () => {
  const f = await fixture(3000);
  const http = new Client({ name: 'compact-http', version: '1' });
  const stdio = new Client({ name: 'compact-stdio', version: '1' });
  const reads = ['phone_status', 'phone_apps', 'phone_notifications', 'phone_media', 'phone_ui'];
  try {
    const configPath = join(f.config.stateFile, '..', 'config.json');
    await writeFile(configPath, JSON.stringify({ ...f.config, port: Number(new URL(f.base).port), publicUrl: f.base }));
    await http.connect(new StreamableHTTPClientTransport(new URL(f.base + '/mcp'), { requestInit: { headers: f.auth } }));
    await stdio.connect(new StdioClientTransport({ command: process.execPath,
      args: ['--import', 'tsx', 'bridge/src/cli.ts', 'mcp', '--config', configPath] }));
    const call = async (client: Client, name: string, args = {}) => {
      const reply = await client.callTool({ name, arguments: args });
      assert.equal(reply.isError, false);
      return JSON.parse((reply.content as { text: string }[])[0]!.text).data;
    };
    for (const client of [http, stdio]) {
      assert.deepEqual(await call(client, 'phone_status'), { connected: false });
      assert.deepEqual(await call(client, 'phone_status', { compact: false }), (await f.call('phone_status')).data);
      const { tools } = await client.listTools();
      const defaults = tools.filter(t => (t.inputSchema.properties?.compact as { default?: boolean })?.default === true);
      assert.deepEqual(defaults.map(t => t.name).sort(), [...reads].sort());
    }
    const ws = await f.connect((await f.pair()).token);
    ws.on('message', raw => {
      const { id, args } = JSON.parse(raw.toString());
      const data = { compact: args.compact ?? null };
      ws.send(JSON.stringify({ type: 'result', id, deviceId: f.deviceId, result: { ok: true, data } }));
    });
    for (const name of reads) {
      const direct = (await f.call(name)).data;
      assert.equal(direct.compact, null, name);
      for (const client of [http, stdio]) {
        assert.deepEqual(await call(client, name), { compact: true }, name);
        assert.deepEqual(await call(client, name, { compact: true }), { compact: true }, name);
        assert.deepEqual(await call(client, name, { compact: false }), { ...direct, compact: false }, name);
      }
    }
  } finally { await http.close(); await stdio.close(); await f.close(); }
});

test('HTTP and stdio apply the configured image budget only to omitted image limits, including batches', async () => {
  const budget = 483921;
  const f = await fixture(3000, undefined, budget);
  const http = new Client({ name: 'images-http', version: '1' });
  const stdio = new Client({ name: 'images-stdio', version: '1' });
  try {
    const ws = await f.connect((await f.pair()).token);
    const configPath = join(f.config.stateFile, '..', 'config.json');
    await writeFile(configPath, JSON.stringify({ ...f.config, port: Number(new URL(f.base).port), publicUrl: f.base }));
    await http.connect(new StreamableHTTPClientTransport(new URL(f.base + '/mcp'), { requestInit: { headers: f.auth } }));
    await stdio.connect(new StdioClientTransport({ command: process.execPath,
      args: ['--import', 'tsx', 'bridge/src/cli.ts', 'mcp', '--config', configPath] }));
    const image = 'content://media/external/images/media/5';
    const video = 'content://media/external/video/media/8';
    const base64 = Buffer.from('synthetic preview').toString('base64');
    const received: unknown[] = [];
    ws.on('message', raw => {
      const req = JSON.parse(raw.toString());
      const batch = req.tool === 'phone_batch';
      const step = batch ? req.args.steps[0] : req;
      received.push(step.args);
      const uri = step.args?.uri;
      const data = step.args?.onOversize === 'thumbnail' ? { base64, mimeType: 'image/jpeg', thumbnail: true }
        : { uri, base64, mimeType: uri === video ? 'video/mp4' : 'image/png' };
      const result = { ok: true, data: batch ? { results: [{ ok: true, data }] } : data };
      ws.send(JSON.stringify({ type: 'result', id: req.id, deviceId: f.deviceId, result }));
    });
    for (const client of [http, stdio]) {
      const mediaTool = (await client.listTools()).tools.find(tool => tool.name === 'phone_media_read')!;
      // 客户端可能会填充目录里的 default，覆盖常驻 Bridge 的 defaultImageBytes。
      assert.deepEqual(mediaTool.inputSchema.properties?.maxBytes, { type: 'integer', minimum: 1, maximum: 8388608 });
      const call = async (name: string, args: Record<string, unknown>, expected: unknown) => {
        const reply = await client.callTool({ name, arguments: args });
        assert.equal(reply.isError, false);
        assert.deepEqual(received.shift(), expected);
        return reply.content as any[];
      };
      const media = 'phone_media_read', screenshot = 'phone_screenshot';
      await call(media, { uri: image }, { uri: image, maxBytes: budget });
      await call(media, { uri: image, maxBytes: 1048576 }, { uri: image, maxBytes: 1048576 });
      await call(media, { uri: video }, { uri: video, maxBytes: 1048576 });
      await call(screenshot, {}, { maxDimension: 1080, maxBytes: budget });
      const preview = { onOversize: 'thumbnail', thumbnailMaxDimension: 256 };
      const content = await call(screenshot, preview, { ...preview, maxDimension: 1080, maxBytes: budget });
      assert.deepEqual(content[0], { type: 'image', mimeType: 'image/jpeg', data: base64 });
      assert.deepEqual(JSON.parse(content[1].text).data, { mimeType: 'image/jpeg', thumbnail: true });
      await call(screenshot, { ...preview, maxBytes: 1048576 }, { ...preview, maxDimension: 1080, maxBytes: 1048576 });
      await call('phone_batch', { steps: [{ tool: media, args: { uri: image } }] }, { uri: image, maxBytes: budget });
      const explicit = { uri: image, maxBytes: 1048576 };
      await call('phone_batch', { steps: [{ tool: media, args: explicit }] }, explicit);
      await call('phone_batch', { steps: [{ tool: screenshot }] }, { maxBytes: budget });
      await call('phone_batch', { steps: [{ tool: screenshot, args: preview }] }, { ...preview, maxBytes: budget });
      await call('phone_batch', { steps: [{ tool: media, args: { uri: video } }] }, { uri: video });
    }
  } finally { await http.close(); await stdio.close(); await f.close(); }
});

const fromPhone = { direction: 'phone_to_bridge', phonePath: '手机/源文件.bin', bridgePath: 'copy.bin' };

test('file tools require safe relative paths and explicit sharing and cannot be batched', async () => {
  const f = await fixture();
  try {
    const ws = await f.connect((await f.pair()).token);
    let dispatched = 0;
    ws.on('message', () => dispatched++);
    const list = 'phone_file_list', transfer = 'phone_file_transfer';
    for (const path of ['', '..', 'a/../b', 'a/./b', '/root', 'a//b', 'a/', 'a\\b', 'D:/x', 'a:b', 'a\0b', 'CON.txt', '.phone-bridge-temp']) {
      assert.equal((await f.call(list, { side: 'bridge', path })).error.code, 'INVALID_ARGUMENT');
      for (const key of ['phonePath', 'bridgePath']) {
        assert.equal((await f.call(transfer, { ...fromPhone, [key]: path })).error.code, 'INVALID_ARGUMENT');
      }
    }
    for (const invalid of [{ direction: 'both' }, { maxBytes: 0 }, { overwrite: true }, { thumbnailMaxDimension: 256 },
      { direction: 'bridge_to_phone', onOversize: 'thumbnail' }]) {
      assert.equal((await f.call(transfer, { ...fromPhone, ...invalid })).error.code, 'INVALID_ARGUMENT');
    }
    for (const step of [{ tool: list, args: { side: 'phone' } }, { tool: transfer, args: fromPhone }]) {
      assert.equal((await f.call('phone_batch', { steps: [step] })).error.code, 'INVALID_ARGUMENT');
    }
    assert.equal((await f.call(transfer, fromPhone)).error.code, 'FILE_TRANSFER_DISABLED');
    assert.equal((await f.call(list, { side: 'bridge' })).error.code, 'FILE_TRANSFER_DISABLED');
    assert.equal(dispatched, 0);
  } finally { await f.close(); }
});

test('both directory listings require phone authorization and Bridge listings cannot follow links', async () => {
  const f = await fixture(3000, {});
  try {
    const ws = await f.connect((await f.pair()).token);
    const phone = { entries: [{ name: 'mobile.bin', type: 'file', sizeBytes: 9 }] };
    let allowed = false;
    ws.on('message', raw => {
      const { id, args } = JSON.parse(raw.toString());
      const result = allowed ? { ok: true, data: args.side === 'phone' ? phone : {} }
        : { ok: false, error: { code: 'CAPABILITY_DENIED', message: 'Synthetic refusal' } };
      ws.send(JSON.stringify({ type: 'result', id, deviceId: f.deviceId, result }));
    });
    const dir = join(f.transferDir, 'folder');
    await mkdir(dir);
    await writeFile(join(dir, 'one.bin'), 'one');
    await writeFile(join(dir, 'two.bin'), 'two');
    await symlink(join(f.transferDir, '..'), join(f.transferDir, 'escape'), 'junction');
    const list = (args: object) => f.call('phone_file_list', { side: 'bridge', ...args });
    for (const side of ['phone', 'bridge']) assert.equal((await list({ side })).error.code, 'CAPABILITY_DENIED');
    allowed = true;
    assert.deepEqual((await list({ side: 'phone' })).data, phone);
    const root = (await list({})).data;
    assert.equal(root.entries.length, 1);
    assert.equal(root.entries[0].name, 'folder');
    assert.equal(root.entries[0].type, 'directory');
    const page = (await list({ path: 'folder', limit: 1 })).data;
    assert.equal(page.entries.length, 1);
    assert.equal(page.entries[0].sizeBytes, 3);
    assert.equal(page.nextOffset, 1);
    const next = (await list({ path: 'folder', limit: 1, offset: page.nextOffset })).data;
    assert.deepEqual([page.entries[0].name, next.entries[0].name].sort(), ['one.bin', 'two.bin']);
    const refused = await list({ path: 'escape' });
    assert.equal(refused.ok, false);
    assert(!JSON.stringify(refused).includes(f.transferDir));
  } finally { await f.close(); }
});

// Simulate the paired phone over the real WebSocket, including acknowledgements and the final receipt.
async function startTransfer(f: Awaited<ReturnType<typeof fixture>>, ws: WebSocket,
  args: typeof fromPhone & { maxBytes?: number; onOversize?: 'thumbnail'; thumbnailMaxDimension?: number }) {
  const receive = () => once(ws, 'message', { signal: AbortSignal.timeout(3000) });
  const request = receive();
  const result = f.call('phone_file_transfer', args);
  const message = JSON.parse((await request)[0].toString());
  assert.equal(message.tool, 'phone_file_transfer');
  const maxBytes = Math.min(args.maxBytes ?? Infinity, f.config.maxFileBytes ?? 64 * 1024 * 1024);
  assert.deepEqual(message.args, { ...args, maxBytes });
  let index = 0;
  const send = (bytes: Buffer, sequence = index++) => {
    const header = Buffer.alloc(40);
    header.write(message.id, 'ascii');
    header.writeUInt32BE(sequence, 36);
    ws.send(Buffer.concat([header, bytes]));
    return header;
  };
  const exchange = async (bytes: Buffer) => {
    const response = receive();
    const header = send(bytes);
    const [frame, binary] = await response;
    assert(binary);
    assert.deepEqual(frame.subarray(0, 40), header);
    assert(frame.length <= 40 + 256 * 1024);
    if (args.direction === 'phone_to_bridge') assert.equal(frame.length, 40);
    return frame.subarray(40) as Buffer;
  };
  const expectCancel = async (bytes: Buffer, sequence?: number) => {
    const response = receive();
    send(bytes, sequence);
    const [frame, binary] = await response;
    assert.equal(binary, false, 'Rejected chunks must not produce data or an acknowledgement');
    assert.deepEqual(JSON.parse(frame.toString()), { type: 'cancel', id: message.id });
  };
  const finish = (bytes: Buffer, thumbnail = false) => {
    const data = { sizeBytes: bytes.length, sha256: createHash('sha256').update(bytes).digest('hex'), thumbnail,
      ...(thumbnail && { width: 128, height: 96 }) };
    ws.send(JSON.stringify({ type: 'result', deviceId: f.deviceId, id: message.id, result: { ok: true, data } }));
    return data;
  };
  return { result, exchange, expectCancel, finish };
}

test('binary transfers round-trip multiple chunks and empty files, publishing only after a valid receipt', async () => {
  const f = await fixture(5000, {});
  try {
    const ws = await f.connect((await f.pair()).token);
    for (const source of [Buffer.alloc(256 * 1024 + 47, Buffer.from([0, 255, 1, 149])), Buffer.alloc(0)]) {
      const args = { ...fromPhone, bridgePath: source.length + '.bin' };
      const path = join(f.transferDir, args.bridgePath);
      const upload = await startTransfer(f, ws, args);
      for (let offset = 0; offset < source.length; offset += 256 * 1024) {
        await upload.exchange(source.subarray(offset, offset + 256 * 1024));
      }
      await upload.exchange(Buffer.alloc(0));
      await assert.rejects(readFile(path), { code: 'ENOENT' });
      const receipt = upload.finish(source);
      const uploaded = await upload.result;
      assert.equal(uploaded.ok, true);
      assert.equal(uploaded.data.sha256, receipt.sha256);
      assert.deepEqual(await readFile(path), source);
      const download = await startTransfer(f, ws, { ...args, direction: 'bridge_to_phone' });
      const chunks: Buffer[] = [];
      while (true) {
        const bytes = await download.exchange(Buffer.alloc(0));
        if (!bytes.length) break;
        chunks.push(bytes);
      }
      const received = Buffer.concat(chunks);
      assert.deepEqual(received, source);
      download.finish(received);
      const downloaded = await download.result;
      assert.equal(downloaded.ok, true);
      assert.equal(downloaded.data.sizeBytes, source.length);
    }
  } finally { await f.close(); }
});

test('a thumbnail requires opt-in and the per-call and Bridge byte limits both apply', async () => {
  const f = await fixture(3000, { maxFileBytes: 32 });
  try {
    const ws = await f.connect((await f.pair()).token);
    const bytes = Buffer.from('synthetic');
    const args = { ...fromPhone, bridgePath: 'preview.jpg', phonePath: 'photo.png' };
    for (const thumbnailMaxDimension of [undefined, 127, 128]) {
      const upload = await startTransfer(f, ws, thumbnailMaxDimension !== undefined
        ? { ...args, maxBytes: bytes.length, onOversize: 'thumbnail', thumbnailMaxDimension }
        : { ...args, maxBytes: 1024 });
      await upload.exchange(bytes);
      await upload.exchange(Buffer.alloc(0));
      upload.finish(bytes, true);
      const result = await upload.result;
      if (thumbnailMaxDimension !== 128) {
        assert.equal(result.error.code, 'BRIDGE_PROTOCOL_ERROR');
        assert.deepEqual(await readdir(f.transferDir), []);
      } else {
        assert.equal(result.data.mimeType, 'image/jpeg');
        assert.equal(result.data.thumbnail, true);
        assert.deepEqual(await readFile(join(f.transferDir, args.bridgePath)), bytes);
      }
    }
    const download = await startTransfer(f, ws, { ...args, maxBytes: bytes.length - 1, direction: 'bridge_to_phone' });
    await download.expectCancel(Buffer.alloc(0));
    assert.equal((await download.result).error.code, 'FILE_TOO_LARGE');
  } finally { await f.close(); }
});

test('a corrupt receipt or a competing destination never publishes or overwrites a file', async () => {
  const f = await fixture(3000, {});
  try {
    const ws = await f.connect((await f.pair()).token);
    const bytes = Buffer.from('synthetic');
    const invalid = await startTransfer(f, ws, fromPhone);
    await invalid.exchange(bytes);
    await invalid.exchange(Buffer.alloc(0));
    invalid.finish(Buffer.alloc(bytes.length));
    assert.equal((await invalid.result).error.code, 'BRIDGE_PROTOCOL_ERROR');
    assert.deepEqual(await readdir(f.transferDir), []);
    const conflict = await startTransfer(f, ws, fromPhone);
    await conflict.exchange(bytes);
    await conflict.exchange(Buffer.alloc(0));
    const path = join(f.transferDir, fromPhone.bridgePath);
    await writeFile(path, 'keep', { flag: 'wx' });
    conflict.finish(bytes);
    assert.equal((await conflict.result).error.code, 'FILE_EXISTS');
    const existing = await startTransfer(f, ws, fromPhone);
    await existing.expectCancel(bytes);
    assert.equal((await existing.result).error.code, 'FILE_EXISTS');
    assert.equal(await readFile(path, 'utf8'), 'keep');
    assert.deepEqual(await readdir(f.transferDir), [fromPhone.bridgePath]);
  } finally { await f.close(); }
});

test('a duplicate chunk number cancels the upload and discards the accepted prefix', async () => {
  const f = await fixture(3000, {});
  try {
    const ws = await f.connect((await f.pair()).token);
    const upload = await startTransfer(f, ws, fromPhone);
    const bytes = Buffer.from('first chunk');
    await upload.exchange(bytes);
    await upload.expectCancel(bytes, 0);
    assert.equal((await upload.result).error.code, 'BRIDGE_PROTOCOL_ERROR');
    assert.deepEqual(await readdir(f.transferDir), []);
  } finally { await f.close(); }
});

for (const code of ['FILE_TOO_LARGE', 'BRIDGE_PROTOCOL_ERROR', 'TIMEOUT', 'PHONE_OFFLINE']) {
  test('an interrupted file upload removes staged chunks on ' + code, async () => {
    const f = await fixture(code === 'TIMEOUT' ? 500 : 3000, code === 'FILE_TOO_LARGE' ? { maxFileBytes: 16 } : {});
    try {
      const ws = await f.connect((await f.pair()).token);
      const upload = await startTransfer(f, ws, fromPhone);
      await upload.exchange(Buffer.alloc(16));
      if (code === 'FILE_TOO_LARGE') await upload.expectCancel(Buffer.from([1]));
      if (code === 'BRIDGE_PROTOCOL_ERROR') await upload.expectCancel(Buffer.alloc(256 * 1024 + 1));
      if (code === 'PHONE_OFFLINE') ws.terminate();
      const result = await upload.result;
      assert.equal(result.error.code, code);
      if (code !== 'FILE_TOO_LARGE') assert.equal(result.error.outcomeUnknown, true);
      assert.deepEqual(await readdir(f.transferDir), []);
    } finally { await f.close(); }
  });
}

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
      { tool: 'phone_ui', waitFor: { target: 'Details', waitMs: 1000, waitForStableMs: 200 },
        args: { query: 'Saved', waitMs: 500 } }, { tool: 'phone_back' }] };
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
    assert.equal((await f.call('phone_batch', { steps: [tap, { ...tap, waitFor: { waitForStableMs: 1000 } }] })).error.code, 'INVALID_ARGUMENT');
    const invalidGuard = await f.call('phone_batch', { steps: [tap, { ...tap, waitFor: { query: ' ', waitMs: 500 } }] });
    assert.equal(invalidGuard.error.code, 'INVALID_ARGUMENT');
    assert.equal(invalidGuard.error.step, 2);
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

test('accessibility reasons survive MCP and stdio calls without breaking legacy peers', async () => {
  const f = await fixture(3000);
  const http = new Client({ name: 'accessibility-http', version: '1' });
  const stdio = new Client({ name: 'accessibility-stdio', version: '1' });
  try {
    const ws = await f.connect((await f.pair()).token);
    const legacy = { code: 'ACCESSIBILITY_UNAVAILABLE', message: 'Service unavailable' };
    const unavailable = { ...legacy, reason: 'ENABLED_BUT_DISCONNECTED' };
    const interrupted = { ...legacy, reason: 'DISCONNECTED_DURING_OPERATION', outcomeUnknown: true };
    const batch = { ok: false, error: { ...interrupted, step: 1, results: [{ ok: false, error: interrupted }] } };
    const requests: string[] = [];
    let oldPhone = false;
    ws.on('message', raw => {
      const req = JSON.parse(raw.toString());
      requests.push(req.tool);
      const result = req.tool === 'phone_batch' ? batch :
        { ok: false, error: oldPhone || !req.acceptErrorReason ? legacy : unavailable };
      ws.send(JSON.stringify({ type: 'result', deviceId: f.deviceId, id: req.id, result }));
    });
    const configPath = join(f.config.stateFile, '..', 'config.json');
    await writeFile(configPath, JSON.stringify({ ...f.config, port: Number(new URL(f.base).port), publicUrl: f.base }));
    await http.connect(new StreamableHTTPClientTransport(new URL(f.base + '/mcp'), { requestInit: { headers: f.auth } }));
    await stdio.connect(new StdioClientTransport({ command: process.execPath,
      args: ['--import', 'tsx', 'bridge/src/cli.ts', 'mcp', '--config', configPath] }));
    const call = async (client: Client, name: string, args = {}) => {
      const reply = await client.callTool({ name, arguments: args });
      assert.equal(reply.isError, true);
      return JSON.parse((reply.content as { text: string }[])[0]!.text);
    };
    for (const client of [http, stdio]) {
      assert.deepEqual(await call(client, 'phone_ui'), { ok: false, error: unavailable });
      assert.deepEqual(await call(client, 'phone_batch', { steps: [{ tool: 'phone_key', args: { key: 'BACK' } }] }), batch);
    }
    assert.deepEqual(await f.call('phone_ui'), { ok: false, error: legacy });
    oldPhone = true;
    assert.deepEqual(await call(http, 'phone_ui'), { ok: false, error: legacy });
    assert.deepEqual(requests, ['phone_ui', 'phone_batch', 'phone_ui', 'phone_batch', 'phone_ui', 'phone_ui']);
  } finally { await http.close(); await stdio.close(); await f.close(); }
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
    assert.equal((await client.listTools()).tools.length, 23);
    const result = await client.callTool({ name: 'phone_status', arguments: {} });
    assert.equal(result.isError, false);
    const offline = JSON.parse((result.content as any[])[0].text);
    assert.equal(offline.ok, true);
    assert.equal(offline.data.connected, false);
  } finally { await client.close(); await f.close(); }
});
