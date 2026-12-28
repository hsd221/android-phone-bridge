import { Server } from '@modelcontextprotocol/sdk/server/index.js';
import { CallToolRequestSchema, ErrorCode, ListToolsRequestSchema, McpError,
  type CallToolResult, type Tool } from '@modelcontextprotocol/sdk/types.js';
import { z } from 'zod';
import { batchInputFor, BRIDGE_VERSION, failure, invalidArguments, isBatchInput, isOperation, isTool, mapBatchResult,
  mediaReadInput, toolDescriptions, toolInputs, type ToolName, type ToolResult } from './protocol.js';

export type Caller = (tool: ToolName, args: unknown, signal?: AbortSignal) => Promise<ToolResult>;

// 只在 MCP 入口改变单次读取的默认值。直连 API 沿用原协议，批内默认值由手机处理。
const compact = z.boolean().default(true);
const uiInput = toolInputs.phone_ui.safeExtend({
  compact: compact.describe('Keep true for nodeId, bounds, selected, checkable, checked and partiallyChecked. Missing enabled=true, other flags=false.'),
  textOnly: z.boolean().optional().describe('Labels only, no nodes. Never combine with compact=false.'),
}).refine(args => !args.textOnly || args.compact, 'textOnly conflicts with compact=false');
const mcpInputs = {
  ...toolInputs,
  phone_status: toolInputs.phone_status.safeExtend({
    compact: compact.describe('false adds permissions, tools, versions, accessibility, Shizuku and unlock diagnostics.'),
  }),
  phone_apps: toolInputs.phone_apps.safeExtend({ compact: compact.describe('true for label/packageName. false adds versions.') }),
  phone_notifications: toolInputs.phone_notifications.safeExtend({
    compact: compact.describe('true for app/time/title/text. false adds IDs, category, ongoing and clearable.'),
  }),
  phone_media: toolInputs.phone_media.safeExtend({
    compact: compact.describe('true for name/size/MIME/date/uri. false adds relativePath and type.'),
  }),
  phone_media_read: mediaReadInput,
  phone_ui: uiInput,
  phone_batch: batchInputFor({ ...toolInputs, phone_ui: uiInput }),
};

// 目录从运行时校验规则生成一次。使用 MCP 默认的 JSON Schema 方言，省去每项重复的声明。
const tools = (Object.keys(mcpInputs) as ToolName[]).map(name => {
  const { $schema, ...schema } = z.toJSONSchema(mcpInputs[name], { io: 'input' });
  const operation = isOperation(name);
  return { name, description: toolDescriptions[name], inputSchema: schema as Tool['inputSchema'],
    annotations: operation
      ? { readOnlyHint: false, destructiveHint: true, idempotentHint: false }
      : { readOnlyHint: true, destructiveHint: false } };
});

export function createMcpServer(call: Caller) {
  const server = new Server({ name: 'android-phone-bridge', version: BRIDGE_VERSION }, { capabilities: { tools: {} } });
  server.setRequestHandler(ListToolsRequestSchema, () => ({ tools }));
  server.setRequestHandler(CallToolRequestSchema, async ({ params }, extra) => {
    if (params.task) throw new McpError(ErrorCode.MethodNotFound, 'Task execution is not supported');
    const tool = params.name;
    if (!isTool(tool)) throw new McpError(ErrorCode.InvalidParams, 'Unknown phone tool');
    const input = mcpInputs[tool].safeParse(params.arguments ?? {});
    if (!input.success) return content(invalidArguments(input.error, argumentHints(input.error, tool, params.arguments)));
    const blocks: CallToolResult['content'] = [];
    if (isBatchInput(input.data)) {
      // textOnly 仅用于投影 MCP 结果，不能透传到严格校验参数的旧版 Bridge 或手机。
      const steps = input.data.steps.map(step => {
        if (step.tool !== 'phone_ui' || !step.args || !('textOnly' in step.args)) return step;
        const { textOnly, ...args } = step.args;
        return { ...step, args };
      });
      const result = await call(tool, { ...input.data, steps }, extra.signal);
      const reply = mapBatchResult(input.data, result, (step, data) =>
        step.tool === 'phone_ui' && step.args?.textOnly ? uiText(data) : appendBinary(blocks, step.tool, data));
      return content(reply, reply.ok || reply.error.results ? blocks : []);
    }
    if (tool === 'phone_ui' && 'textOnly' in input.data) {
      const { textOnly, ...args } = input.data;
      const result = await call(tool, args, extra.signal);
      if (!result.ok || !textOnly) return content(result);
      const data = uiText(result.data);
      return content(data ? { ok: true, data } : failure('BRIDGE_PROTOCOL_ERROR', 'Invalid UI result'));
    }
    const result = await call(tool, input.data, extra.signal);
    if (!result.ok || !isBinary(tool)) return content(result);
    const metadata = appendBinary(blocks, tool, result.data);
    return metadata ? content({ ok: true, data: metadata }, blocks)
      : content(failure('BRIDGE_PROTOCOL_ERROR', 'Invalid binary result'));
  });
  return server;
}

// 只显示校验规则中的字段名和约束，不回显未知键、文本或 URI。
function argumentHint(issue: z.ZodError['issues'][number], tool: ToolName, args?: Record<string, unknown>) {
  const field = issue.path.at(-1);
  switch (issue.code) {
    case 'unrecognized_keys': {
      const [, index] = issue.path;
      if (tool === 'phone_batch' && typeof index === 'number') {
        if (field === 'waitFor') return 'Unknown condition. Use query or target, waitMs, waitForStableMs';
        if (field !== 'args') return 'Unknown argument. Use tool, args, delayMs, waitFor';
        const step = Array.isArray(args?.steps) ? args.steps[index] : undefined;
        if (!step || typeof step.tool !== 'string' || !isTool(step.tool)) return 'Unknown argument';
        tool = step.tool;
      }
      const fields = Object.keys(mcpInputs[tool].shape);
      return fields.length ? `Unknown argument. Use only ${fields.join(', ')}` : 'No arguments allowed. Use {}';
    }
    case 'invalid_type': return `expected ${issue.expected}`;
    case 'invalid_value': return field === 'tool'
      ? 'use phone_* except batch, files, lock or unlock'
      : `use ${issue.values.join(' | ')}`;
    case 'invalid_format':
      if (field === 'uri') return 'use a URI from phone_media';
      if (field === 'packageName') return 'use a package from phone_apps';
      return 'invalid format';
    case 'too_big':
    case 'too_small': {
      const max = issue.code === 'too_big';
      const bound = max ? issue.maximum : issue.minimum;
      const op = issue.exact ? '=' : `${max ? '<' : '>'}${issue.inclusive ? '=' : ''}`;
      const unit = issue.origin === 'array' ? ' items' : issue.origin === 'string' ? ' UTF-16 units' : '';
      return `${op}${bound}${unit}`;
    }
    default: return issue.message;
  }
}

function argumentHints(error: z.ZodError, tool: ToolName, args?: Record<string, unknown>) {
  const hints = new Map<string, string>();
  for (const issue of error.issues) {
    const [root, i, ...path] = issue.path;
    const field = root === 'steps' && typeof i === 'number'
      ? `step ${i + 1} ${path.join('.')}`.trimEnd() : issue.path.join('.');
    if (!hints.has(field)) hints.set(field, argumentHint(issue, tool, args));
    if (hints.size === 3) break;
  }
  return Array.from(hints, ([field, hint]) => field ? `${field}: ${hint}` : hint).join('. ');
}

const uiSnapshot = z.object({
  packageName: z.string(), capturedAt: z.number(), truncated: z.boolean(), truncationReasons: z.array(z.string()).optional(),
  nodes: z.array(z.object({ text: z.string().nullish(), description: z.string().nullish(), password: z.boolean().optional() })).max(500),
});

function uiText(data: unknown) {
  const snapshot = uiSnapshot.safeParse(data);
  if (!snapshot.success) return;
  const { nodes, ...metadata } = snapshot.data;
  const texts: string[] = [];
  for (const { text, description, password } of nodes) {
    if (password) { texts.push('[redacted]'); continue; }
    if (text) texts.push(text);
    if (description && description !== text) texts.push(description);
  }
  return { ...metadata, texts };
}

function isBinary(tool: ToolName) {
  return tool === 'phone_screenshot' || tool === 'phone_media_read';
}

function appendBinary(blocks: CallToolResult['content'], tool: ToolName, data: unknown): Record<string, unknown> | undefined {
  if (!data || typeof data !== 'object' || Array.isArray(data)) return;
  const row = data as Record<string, unknown>;
  if (!isBinary(tool)) return row;
  const { base64, ...metadata } = row;
  const { mimeType, uri } = metadata;
  if (typeof base64 !== 'string' || typeof mimeType !== 'string') return;
  if (tool === 'phone_screenshot') {
    if (mimeType !== 'image/png' && !(mimeType === 'image/jpeg' && metadata.thumbnail === true)) return;
    blocks.push({ type: 'image', data: base64, mimeType });
  } else if (typeof uri === 'string') {
    if (['image/png', 'image/jpeg', 'image/webp', 'image/gif'].includes(mimeType)) {
      blocks.push({ type: 'image', data: base64, mimeType });
    } else {
      blocks.push({ type: 'resource', resource: { uri, mimeType, blob: base64 } });
    }
  } else return;
  return metadata;
}

function content(result: ToolResult, blocks: CallToolResult['content'] = []): CallToolResult {
  blocks.push({ type: 'text', text: JSON.stringify(result) });
  return { content: blocks, isError: !result.ok };
}
