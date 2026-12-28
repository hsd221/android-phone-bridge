import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { createMcpServer } from '../src/mcp.js';
import { isOperation, toolInputs, type ToolResult } from '../src/protocol.js';

const packageName = 'com.example.app';
const input = { tool: 'phone_input', args: { text: 'demo', target: 'Name' } };
const tap = { tool: 'phone_tap', args: { target: 'Save', waitMs: 1000 } };
const status = { tool: 'phone_status' };
const screen = { tool: 'phone_screenshot' };
const batch = { packageName, steps: [input, tap, status] };

test('one batch validates each step before dispatch, including inherited packages and fresh targets', () => {
  const schema = toolInputs.phone_batch;
  assert(schema.safeParse(batch).success);
  assert(schema.safeParse({ steps: [status, { tool: 'phone_ui', delayMs: 10, args: { compact: false } }] }).success);
  assert(schema.safeParse({ packageName, steps: [tap, { ...tap, args: { ...tap.args, packageName: 'com.example.other' } }] }).success);
  assert(schema.safeParse({ steps: Array(8).fill(status) }).success);
  assert(schema.safeParse({ mode: 'parallel', steps: [status, screen, { tool: 'phone_ui' }] }).success);
  assert(isOperation('phone_batch'));
  assert(isOperation('phone_batch', batch));
  assert(!isOperation('phone_batch', { steps: [status, screen] }));
  for (const invalid of [
    {}, { steps: [] }, { steps: Array(9).fill(status) }, { steps: [tap] }, { packageName, steps: [tap, { tool: 'phone_tap', args: { x: 1 } }] },
    { packageName, steps: [input, { tool: 'phone_tap', args: { nodeId: 'old' } }] },
    { steps: [{ tool: 'phone_ui' }, { tool: 'phone_input', args: { packageName, text: 'a', nodeId: 'old' } }] },
    { packageName, mode: 'parallel', steps: [status, tap] }, { mode: 'parallel', steps: [screen, screen] },
    { mode: 'parallel', steps: [status, status] }, { mode: 'parallel', steps: [{ ...status, delayMs: 1 }] },
    { steps: [screen, { tool: 'phone_media_read', args: { uri: 'content://media/external/images/media/8' } }] },
    { steps: [{ ...status, delayMs: 5001 }] }, { steps: [{ ...status, delayMs: 0.2 }] },
    { steps: [{ ...status, args: { unexpected: 1 } }] }, { steps: [{ ...status, bypass: true }] },
    { steps: [{ tool: 'phone_batch', args: batch }] }, { steps: [{ tool: 'phone_unlock' }] },
    { steps: [{ tool: 'phone_lock' }] }, { steps: [{ tool: '__proto__' }] }, { steps: [{ tool: 'constructor' }] },
    { steps: [{ tool: 'phone_shell' }] }, { ...batch, retry: true },
  ]) assert.equal(schema.safeParse(invalid).success, false, JSON.stringify(invalid));
});

test('sequence conditions are strict read checks that invalidate old IDs and never run in parallel', () => {
  const guarded = (waitFor: unknown) => ({ tool: 'phone_tap', args: { x: 1, y: 2 }, waitFor });
  const accepts = (...steps: unknown[]) => toolInputs.phone_batch.safeParse({ packageName, steps }).success;
  for (const waitFor of [{ target: 'Ready' }, { query: 'Ready', waitMs: 0 },
    { query: 'Done', waitMs: 1000, waitForStableMs: 100 }, { waitForStableMs: 100 }]) {
    assert(accepts(tap, guarded(waitFor)));
  }
  for (const invalid of [{}, null, 'Ready', { target: ' ' }, { query: 'x'.repeat(201) },
    { query: 'Saved', target: 'Saved' }, { target: 'Save', waitMs: -1 }, { waitMs: 150 },
    { waitMs: 200, waitForStableMs: 200 }, { query: 'ok', unexpected: true }, { nodeId: 'old' }]) {
    assert(!accepts(tap, guarded(invalid)));
  }
  const waitFor = { target: 'Ready' };
  const byId = { tool: 'phone_tap', args: { nodeId: 'old' } };
  assert(!accepts({ ...byId, waitFor }));
  assert(!accepts({ ...status, waitFor }, byId));
  assert(!toolInputs.phone_batch.safeParse({ mode: 'parallel', steps: [{ ...status, waitFor }] }).success);
});

test('MCP batch keeps successful binary content exactly once, including partial failure', async () => {
  const base64 = Buffer.from('synthetic batch image').toString('base64');
  const data = { mimeType: 'image/png', base64, width: 20 };
  const failed = { code: 'APP_CHANGED', message: 'Synthetic refusal' };
  let result: ToolResult = { ok: true, data: { results: [{ ok: true, data }, { ok: true, data: { accepted: true } }] } };
  let calls = 0;
  const server = createMcpServer(async () => { calls++; return result; });
  const client = new Client({ name: 'batch-test', version: '1' });
  const [local, remote] = InMemoryTransport.createLinkedPair();
  try {
    await server.connect(remote);
    await client.connect(local);
    const tool = (await client.listTools()).tools.find(t => t.name === 'phone_batch')!;
    assert.equal(tool.annotations?.destructiveHint, true);
    assert.equal(tool.annotations?.idempotentHint, false);
    const steps = tool.inputSchema.properties?.steps as {
      items: { properties: { args: { description: string }; delayMs: { description: string } } };
    };
    assert.match(steps.items.properties.args.description, /tool/i);
    assert.match(steps.items.properties.delayMs.description, /before.*step/i);
    assert.match(tool.description!, /phone_screenshot.*phone_media_read/);
    const args = { packageName, steps: [screen, tap] };
    const call = (args: unknown) => client.callTool({ name: 'phone_batch', arguments: args as Record<string, unknown> });
    const invalid = await call({ ...args, mode: 'parallel' });
    assert.equal(invalid.isError, true);
    assert.equal(calls, 0);
    for (const partial of [false, true]) {
      if (partial) result = { ok: false, error: { ...failed, step: 2,
        results: [{ ok: true, data }, { ok: false, error: failed }] } };
      const reply = await call(args);
      assert.equal(reply.isError, partial);
      const [image, text] = reply.content as any[];
      assert.equal(image.type, 'image');
      assert.equal(image.data, base64);
      assert.equal(text.type, 'text');
      assert(!text.text.includes(base64));
      const parsed = JSON.parse(text.text);
      assert.equal((partial ? parsed.error : parsed.data).results[0].data.width, 20);
      if (partial) assert.equal(parsed.error.step, 2);
    }
    assert.equal(calls, 2);
    const uri = 'content://media/external/video/media/12';
    const video = { tool: 'phone_media_read', args: { uri } };
    result = { ok: true, data: { results: [{ ok: true, data: { base64, uri, mimeType: 'video/mp4' } }] } };
    const resource = await call({ steps: [video] });
    assert.equal(resource.isError, false);
    const [movie, metadata] = resource.content as any[];
    assert.equal(movie.type, 'resource');
    assert.equal(movie.resource.blob, base64);
    assert(!metadata.text.includes(base64));
    result = { ok: true, data: { results: [{ ok: true, data: { base64, mimeType: 'video/mp4' } }] } };
    const malformed = await call({ steps: [video] });
    assert.equal(malformed.isError, true);
    assert(!JSON.stringify(malformed).includes(base64));
    result = { ok: true, data: { results: [{ ok: true, data }] } };
    const short = await call(args);
    assert.equal(short.isError, true);
    assert.equal(JSON.parse((short.content as any[])[0].text).error.outcomeUnknown, true);
    assert(!JSON.stringify(short).includes(base64));
  } finally { await client.close(); await server.close(); }
});
