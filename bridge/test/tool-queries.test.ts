import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { createMcpServer } from '../src/mcp.js';
import { toolInputs } from '../src/protocol.js';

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
    const apps = tools.find(item => item.name === 'phone_apps')!;
    assert.deepEqual(Object.keys(apps.inputSchema.properties!).sort(), ['compact', 'includeSystem', 'limit', 'offset', 'query']);
    for (const tool of tools) {
      assert.equal(tool.inputSchema.type, 'object');
      assert.equal(tool.inputSchema.additionalProperties, false);
      assert.equal(tool.annotations?.destructiveHint, !tool.annotations?.readOnlyHint);
    }
    assert.deepEqual(tools.find(item => item.name === 'phone_tap')?.inputSchema.required, ['packageName']);
    const description = (name: string) => tools.find(item => item.name === name)!.description!;
    assert.match(description('phone_tap'), /phone_ui grant/);
    assert.match(description('phone_tap'), /x\+y.*durationMs/);
    assert.match(description('phone_tap'), /500/);
    for (const name of ['phone_file_transfer', 'phone_screenshot', 'phone_media_read']) {
      assert.match(description(name), /onOversize=thumbnail.*thumbnailMaxDimension.*1024/);
    }
    const args = { ...app, target: 'Continue', waitMs: 800 };
    const refusal = await client.callTool({ name: 'phone_tap', arguments: { ...args, nodeId: 'old' } });
    assert.equal(refusal.isError, true);
    assert.equal(JSON.parse((refusal.content as any[])[0].text).error.code, 'INVALID_ARGUMENT');
    assert(!JSON.stringify(refusal).includes('Continue'), 'validation errors must not echo target text');
    assert.equal((await client.callTool({ name: 'phone_tap', arguments: args })).isError, false);
    assert.deepEqual(sent, [{ name: 'phone_tap', args }]);
  } finally { await client.close(); await server.close(); }
});
