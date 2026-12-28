import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { createMcpServer } from '../src/mcp.js';
import { toolInputs, type ToolResult } from '../src/protocol.js';

const app = { packageName: 'com.example.app' };

test('standalone and batch preflight count UTF-16 units and reject blank selectors consistently with Android', () => {
  const cases = [
    ['phone_apps', {}, 'query', 200], ['phone_ui', {}, 'query', 200],
    ['phone_tap', app, 'target', 200], ['phone_input', { ...app, text: '' }, 'target', 200],
    ['phone_tap', app, 'nodeId', 100], ['phone_input', { ...app, text: '' }, 'nodeId', 100],
    ['phone_input', app, 'text', 10000], ['phone_set_clipboard', {}, 'text', 10000],
  ] as const;
  for (const [name, base, field, max] of cases) {
    const exact = '𠮷'.repeat(max / 2);
    const invalid = [exact + 'a'];
    if (field === 'target' || field === 'query') invalid.push('\u001c', '\u001f\t\ufeff', '\u00a0\u3000', '\ufeff');
    for (const value of [exact, ...invalid]) {
      const args = { ...base, [field]: value };
      assert.equal(toolInputs[name].safeParse(args).success, value === exact, `${name}.${field}`);
      assert.equal(toolInputs.phone_batch.safeParse({ steps: [{ tool: name, args }] }).success, value === exact);
    }
  }
});

test('focused reads keep ordinary requests compatible and validate paging, filters and waits', () => {
  assert.deepEqual(toolInputs.phone_status.parse({}), {});
  assert.deepEqual(toolInputs.phone_apps.parse({}), { includeSystem: false });
  assert.deepEqual(toolInputs.phone_ui.parse({}), { maxNodes: 300 });
  assert.deepEqual(toolInputs.phone_notifications.parse({}), { maxItems: 50 });
  assert.deepEqual(toolInputs.phone_media.parse({}), { kind: 'all', limit: 50 });
  for (const name of ['phone_apps', 'phone_ui', 'phone_notifications', 'phone_status', 'phone_media'] as const) {
    assert(toolInputs[name].safeParse({ compact: true }).success);
    for (const compact of [0, 'true', null]) assert(!toolInputs[name].safeParse({ compact }).success);
  }
  assert(toolInputs.phone_apps.safeParse({ query: 'demo', offset: 20, limit: 100 }).success);
  for (const args of [{ offset: -1 }, { limit: 0 }, { limit: 201 }, { offset: 1.5 }, { query: '  ' }, { query: 1 }]) {
    assert(!toolInputs.phone_apps.safeParse(args).success);
  }
  assert(toolInputs.phone_ui.safeParse({ query: 'Search', actionableOnly: true, waitMs: 5000 }).success);
  for (const args of [{ actionableOnly: 1 }, { waitMs: 100 }, { query: 'a', waitMs: 5001 }, { query: '' }]) {
    assert(!toolInputs.phone_ui.safeParse(args).success);
  }
});

test('container filtering is opt-in for standalone and batched UI reads', () => {
  for (const collapseContainers of [true, false, null, 1, 'true']) {
    const args = { collapseContainers };
    const valid = typeof collapseContainers === 'boolean';
    assert.equal(toolInputs.phone_ui.safeParse(args).success, valid);
    assert.equal(toolInputs.phone_batch.safeParse({ steps: [{ tool: 'phone_ui', args }] }).success, valid);
  }
  assert.deepEqual(toolInputs.phone_ui.parse({ compact: true }), { maxNodes: 300, compact: true });
});

test('one-shot screenshot retry is optional, boolean, and scoped to screenshots', () => {
  assert.deepEqual(toolInputs.phone_screenshot.parse({}), { maxDimension: 1080 });
  for (const retryOnUiChange of [false, true, 'yes', 1, null]) {
    const args = { retryOnUiChange };
    const valid = typeof retryOnUiChange === 'boolean';
    assert.equal(toolInputs.phone_screenshot.safeParse(args).success, valid);
    assert.equal(toolInputs.phone_batch.safeParse({ mode: 'parallel', steps: [{ tool: 'phone_screenshot', args }] }).success, valid);
    assert(!toolInputs.phone_tap.safeParse({ ...app, x: 10, y: 20, ...args }).success);
  }
});

test('stability waits require a usable timeout and fresh targets for actions', () => {
  for (const name of ['phone_ui', 'phone_tap', 'phone_input'] as const) {
    const base = name === 'phone_ui' ? {} : { ...app, target: 'Save', ...(name === 'phone_input' && { text: 'demo' }) };
    for (const [timing, valid] of [
      [{ waitForStableMs: 250 }, true], [{ waitForStableMs: 1, waitMs: 5000 }, true],
      [{ waitForStableMs: 0 }, false], [{ waitForStableMs: -1 }, false], [{ waitForStableMs: 1.5 }, false],
      [{ waitForStableMs: '1' }, false], [{ waitForStableMs: 5000 }, false], [{ waitForStableMs: 200, waitMs: 200 }, false],
      [{ waitForStableMs: 200, waitMs: 199 }, false],
    ] as const) {
      const args = { ...base, ...timing };
      assert.equal(toolInputs[name].safeParse(args).success, valid);
      assert.equal(toolInputs.phone_batch.safeParse({ steps: [{ tool: name, args }] }).success, valid);
    }
  }
  assert(toolInputs.phone_ui.safeParse({ query: 'Save', waitMs: 2000, waitForStableMs: 300 }).success);
  assert(!toolInputs.phone_tap.safeParse({ ...app, x: 0, y: 1, waitForStableMs: 100 }).success);
  assert(!toolInputs.phone_input.safeParse({ ...app, nodeId: 'old', text: '', waitForStableMs: 100 }).success);
  for (const waitMs of [1.8446744073709552e19, 1e301, -1.8446744073709552e19]) {
    assert(!toolInputs.phone_ui.safeParse({ waitForStableMs: waitMs }).success);
    assert(!toolInputs.phone_batch.safeParse({ steps: [{ tool: 'phone_status', waitFor: { query: 'Ready', waitMs } }] }).success);
  }
});

test('unique targets cannot be combined with stale IDs, coordinates or unbounded waits', () => {
  for (const tool of ['phone_input', 'phone_tap'] as const) {
    const args = { ...app, ...(tool === 'phone_input' ? { text: 'demo' } : {}) };
    assert(toolInputs[tool].safeParse({ ...args, target: 'com.example.app:id/title', waitMs: 1000 }).success);
    for (const extra of [{ target: '' }, { target: '  ' }, { target: 'x'.repeat(201) }, { target: 'X', x: 1, y: 2 },
      { target: 'X', nodeId: 'id' }, { target: 'X', waitMs: -1 }, { target: 'X', waitMs: 5001 },
      { nodeId: 'id', waitMs: 1 }, { nodeId: '' }]) {
      assert(!toolInputs[tool].safeParse({ ...args, ...extra }).success);
    }
  }
});

test('clickable parents are opt-in for exact short taps only', () => {
  const args = { ...app, target: 'Details', allowClickableParent: true };
  assert.deepEqual(toolInputs.phone_tap.parse(args), args);
  assert(toolInputs.phone_batch.safeParse({ steps: [{ tool: 'phone_tap', args }] }).success);
  assert(!toolInputs.phone_input.safeParse({ ...args, text: 'test' }).success);
  for (const invalid of [
    { ...args, durationMs: 500 }, { ...args, allowClickableParent: 1 },
    { ...app, x: 10, y: 20, allowClickableParent: true }, { ...app, nodeId: 'old', allowClickableParent: true },
  ]) assert(!toolInputs.phone_tap.safeParse(invalid).success);
});

test('MCP advertises focused reads and validates exclusive targets before calling the phone', async () => {
  const sent: unknown[] = [];
  const server = createMcpServer(async (name, args) => {
    sent.push({ name, args });
    return { ok: true, data: { accepted: true } };
  });
  const [local, remote] = InMemoryTransport.createLinkedPair();
  const client = new Client({ name: 'query-contract-test', version: '1' });
  try {
    await server.connect(remote);
    await client.connect(local);
    const { tools } = await client.listTools();
    const findTool = (name: string) => tools.find(item => item.name === name)!;
    const apps = findTool('phone_apps');
    assert.deepEqual(Object.keys(apps.inputSchema.properties!).sort(), ['compact', 'includeSystem', 'limit', 'offset', 'query']);
    for (const tool of tools) {
      assert.equal(tool.inputSchema.type, 'object');
      assert.equal(tool.inputSchema.additionalProperties, false);
      assert.equal(tool.annotations?.destructiveHint, !tool.annotations?.readOnlyHint);
    }
    assert.deepEqual(findTool('phone_tap').inputSchema.required, ['packageName']);
    const description = (name: string) => findTool(name).description!;
    assert.match(description('phone_tap'), /phone_ui grant/);
    assert.match(description('phone_tap'), /x\+y.*durationMs/);
    assert.match(description('phone_tap'), /500/);
    for (const name of ['phone_file_transfer', 'phone_screenshot', 'phone_media_read']) {
      assert.match(description(name), /onOversize=thumbnail.*thumbnailMaxDimension.*1024/);
    }
    const hint = (name: string, field: string) =>
      (findTool(name).inputSchema.properties?.[field] as { description?: string })?.description ?? '';
    assert.match(hint('phone_ui', 'waitMs'), /query/);
    assert.match(hint('phone_ui', 'waitForStableMs'), /bounds.*waitMs/);
    assert.match(hint('phone_tap', 'allowClickableParent'), /target.*ancestor/);
    assert.match(hint('phone_screenshot', 'retryOnUiChange'), /once.*window/);
    assert.match(description('phone_ui'), /textOnly.*compact=false/);
    assert.match(hint('phone_ui', 'compact'), /nodeId.*bounds/);
    assert.match(hint('phone_ui', 'collapseContainers'), /children/);
    assert.match(hint('phone_status', 'compact'), /false.*permission/i);
    assert.match(hint('phone_apps', 'compact'), /false.*version/i);
    assert.match(hint('phone_notifications', 'compact'), /false.*category/i);
    assert.match(hint('phone_media', 'compact'), /false.*relativePath/);
    for (const name of ['phone_tap', 'phone_input']) {
      assert.match(hint(name, 'waitMs'), /target/);
      assert.match(hint(name, 'waitForStableMs'), /target/);
      assert.match(hint(name, 'target'), /exact.*viewId/i);
      assert.match(hint(name, 'nodeId'), /phone_ui/);
    }
    assert.match(hint('phone_media_read', 'uri'), /phone_media/);
    const args = { ...app, target: 'Continue', waitMs: 800 };
    const refusal = await client.callTool({ name: 'phone_tap', arguments: { ...args, nodeId: 'old' } });
    assert.equal(refusal.isError, true);
    assert.equal(JSON.parse((refusal.content as any[])[0].text).error.code, 'INVALID_ARGUMENT');
    assert(!JSON.stringify(refusal).includes('Continue'), 'validation errors must not echo target text');
    assert.equal((await client.callTool({ name: 'phone_tap', arguments: args })).isError, false);
    assert.deepEqual(sent, [{ name: 'phone_tap', args }]);
  } finally { await client.close(); await server.close(); }
});

test('MCP textOnly preserves distinct labels, repeated rows and truncation without leaking node data', async () => {
  const long = '𠮷'.repeat(1000);
  const details = { ...app, capturedAt: 123, truncated: true, truncationReasons: ['maxNodes', 'missingChild'] };
  const data = { ...details, snapshotId: 'private', nodes: [
    { text: 'Save', description: 'Save', nodeId: 'private' }, { description: 'Back' },
    { text: 'Save', description: 'Confirm' }, { viewId: 'private' }, { text: long },
    { password: true, text: 'private', description: 'private' },
  ] };
  const expected = { ...details, texts: ['Save', 'Back', 'Save', 'Confirm', long, '[redacted]'] };
  let result: ToolResult = { ok: true, data };
  const sent: unknown[] = [];
  const server = createMcpServer(async (_, args) => { sent.push(args); return result; });
  const client = new Client({ name: 'text-only-test', version: '1' });
  const [local, remote] = InMemoryTransport.createLinkedPair();
  try {
    await server.connect(remote);
    await client.connect(local);
    const ui = (await client.listTools()).tools.find(tool => tool.name === 'phone_ui')!;
    const { description, ...textOnly } = ui.inputSchema.properties?.textOnly as { type: string; description: string };
    assert.deepEqual(textOnly, { type: 'boolean' });
    assert.match(description, /compact=false/);
    const call = async (name: string, args: Record<string, unknown>, error = false) => {
      const reply = await client.callTool({ name, arguments: args });
      assert.equal(reply.isError, error);
      return JSON.parse((reply.content as { text: string }[])[0]!.text);
    };
    const args = { query: 'Save', waitMs: 500, textOnly: true };
    const step = { tool: 'phone_ui', args };
    assert(!toolInputs.phone_ui.safeParse(args).success);
    assert(!toolInputs.phone_batch.safeParse({ steps: [step] }).success);
    assert.deepEqual(await call('phone_ui', args), { ok: true, data: expected });
    assert.deepEqual(sent.pop(), { query: 'Save', waitMs: 500, maxNodes: 300, compact: true });
    for (const options of [{}, { compact: false }]) {
      assert.deepEqual(await call('phone_ui', options), { ok: true, data });
      assert.deepEqual(sent.pop(), { maxNodes: 300, compact: options.compact ?? true });
    }
    assert.deepEqual((await call('phone_ui', { textOnly: false })).data, data);
    assert.deepEqual(sent.pop(), { maxNodes: 300, compact: true });
    const empty = { ...app, capturedAt: 124, truncated: true };
    result = { ok: true, data: { results: [{ ok: true, data: { ...empty, nodes: [] } }, { ok: true, data }] } };
    const mixed = await call('phone_batch', { steps: [step, { tool: 'phone_ui', args: { compact: false } }] });
    assert.deepEqual(mixed.data.results, [{ ok: true, data: { ...empty, texts: [] } }, { ok: true, data }]);
    assert.equal(sent.length, 1);
    sent.pop();
    const failed = { code: 'APP_CHANGED', message: 'Synthetic refusal', outcomeUnknown: true };
    const action = { tool: 'phone_tap', args: { target: 'Save' } };
    result = { ok: false, error: { ...failed, step: 2, results: [{ ok: true, data }, { ok: false, error: failed }] } };
    const partial = await call('phone_batch', { ...app, steps: [step, action] }, true);
    assert.deepEqual(partial.error, { ...failed, step: 2, results: [{ ok: true, data: expected }, { ok: false, error: failed }] });
    assert.deepEqual(sent.pop(), { ...app, mode: 'sequence', steps: [{ tool: 'phone_ui', args: { query: 'Save', waitMs: 500 } }, action] });
    for (const invalid of [{ textOnly: 1 }, { textOnly: true, compact: false }, { textOnly: true, waitMs: 10 }]) {
      assert.equal((await call('phone_ui', invalid, true)).error.code, 'INVALID_ARGUMENT');
      const batch = await call('phone_batch', { ...app, steps: [action, { tool: 'phone_ui', args: invalid }] }, true);
      assert.equal(batch.error.step, 2);
    }
    assert.equal(sent.length, 0);
    result = { ok: true, data: { ...details, nodes: [null] } };
    assert.equal((await call('phone_ui', args, true)).error.code, 'BRIDGE_PROTOCOL_ERROR');
    result = { ok: true, data: { results: [{ ok: true, data: { accepted: true } }, result] } };
    const malformed = await call('phone_batch', { ...app, steps: [action, step] }, true);
    assert.equal(malformed.error.code, 'BRIDGE_PROTOCOL_ERROR');
    assert.equal(malformed.error.outcomeUnknown, true);
  } finally { await client.close(); await server.close(); }
});

test('MCP argument errors give short, one-based corrections without exposing values or dispatching', async () => {
  let calls = 0;
  const server = createMcpServer(async () => { calls++; return { ok: true, data: {} }; });
  const client = new Client({ name: 'argument-hints', version: '1' });
  const [local, remote] = InMemoryTransport.createLinkedPair();
  try {
    await server.connect(remote);
    await client.connect(local);
    const problem = async (name: string, args: Record<string, unknown>, step?: number) => {
      const reply = await client.callTool({ name, arguments: args });
      assert.equal(reply.isError, true);
      assert(!JSON.stringify(reply).includes('private'));
      const { error } = JSON.parse((reply.content as { text: string }[])[0]!.text);
      assert.equal(error.code, 'INVALID_ARGUMENT');
      assert.equal(error.step, step);
      assert(!error.outcomeUnknown);
      assert(!/steps\.\d|pattern|Invalid option/.test(error.message));
      return error.message as string;
    };
    const invalidTool = await problem('phone_batch', { steps: [{ tool: 'phone_status' }, { tool: 'private' }] }, 2);
    assert.match(invalidTool, /step 2.*tool/i);
    assert(invalidTool.length < 100);
    const invalidUri = await problem('phone_media_read', { uri: 'private' });
    assert.match(invalidUri, /phone_media/);
    assert.equal(invalidUri.match(/uri:/gi)?.length, 1);
    const badStep = await problem('phone_batch', { steps: [
      { tool: 'phone_open_app', args: app }, { tool: 'phone_media_read', args: { uri: 'private' } },
    ] }, 2);
    assert.match(badStep, /step 2.*args.uri.*phone_media/i);
    assert.match(await problem('phone_key', { key: 'private' }), /HOME.*BACK.*ENTER.*TAB/);
    assert.match(await problem('phone_ui', { maxNodes: 501 }), /maxNodes.*500/);
    assert.match(await problem('phone_open_app', { packageName: 'private' }), /phone_apps/);
    assert.match(await problem('phone_input', { ...app, private: 'private' }), /text.*string/);
    assert.match(await problem('phone_batch', { steps: [{ tool: 'phone_status', args: { private: 'private' } }] }, 1), /argument.*compact/i);
    assert.match(await problem('phone_batch', { steps: [
      { tool: 'phone_status' }, { tool: 'phone_back', args: app, waitFor: { target: 'private', private: true } },
    ] }, 2), /waitFor.*query.*target/);
    assert.match(await problem('phone_unlock', { private: 'private' }), /\{\}/);
    assert.match(await problem('phone_ui', { private: 'private' }), /textOnly/);
    assert.equal(calls, 0);
  } finally { await client.close(); await server.close(); }
});
