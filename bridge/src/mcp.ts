import { Server } from '@modelcontextprotocol/sdk/server/index.js';
import { CallToolRequestSchema, ErrorCode, ListToolsRequestSchema, McpError,
  type CallToolResult, type Tool } from '@modelcontextprotocol/sdk/types.js';
import { z } from 'zod';
import { BRIDGE_VERSION, invalidArguments, isOperation, isTool, toolDescriptions, toolInputs,
  type ToolName, type ToolResult } from './protocol.js';

export type Caller = (tool: ToolName, args: unknown, signal?: AbortSignal) => Promise<ToolResult>;

// 目录从运行时校验规则生成一次。使用 MCP 默认的 JSON Schema 方言，省去每项重复的声明。
const tools = (Object.keys(toolInputs) as ToolName[]).map(name => {
  const { $schema, ...schema } = z.toJSONSchema(toolInputs[name], { io: 'input' });
  const operation = isOperation(name);
  return { name, description: toolDescriptions[name], inputSchema: schema as Tool['inputSchema'],
    annotations: { readOnlyHint: !operation, destructiveHint: operation, idempotentHint: !operation, openWorldHint: true } };
});

export function createMcpServer(call: Caller) {
  const server = new Server({ name: 'android-phone-bridge', version: BRIDGE_VERSION }, { capabilities: { tools: {} } });
  server.setRequestHandler(ListToolsRequestSchema, () => ({ tools }));
  server.setRequestHandler(CallToolRequestSchema, async ({ params }, extra) => {
    if (params.task) throw new McpError(ErrorCode.MethodNotFound, 'Task execution is not supported');
    const tool = params.name;
    if (!isTool(tool)) throw new McpError(ErrorCode.InvalidParams, 'Unknown phone tool');
    const input = toolInputs[tool].safeParse(params.arguments ?? {});
    if (!input.success) return content(tool, invalidArguments(input.error));
    return content(tool, await call(tool, input.data, extra.signal));
  });
  return server;
}

function content(tool: ToolName, result: ToolResult): CallToolResult {
  if (tool === 'phone_screenshot' && result.ok) {
    const data = result.data as { base64?: unknown; mimeType?: unknown } | null;
    if (data && typeof data.base64 === 'string' && data.mimeType === 'image/png') {
      const { base64: _base64, ...metadata } = data;
      return { content: [{ type: 'image' as const, data: data.base64, mimeType: 'image/png' },
        { type: 'text' as const, text: JSON.stringify({ ok: true, data: metadata }) }], isError: false };
    }
  }
  if (tool === 'phone_media_read' && result.ok) {
    const data = result.data as { base64?: unknown; mimeType?: unknown; uri?: unknown } | null;
    if (data && typeof data.base64 === 'string' && typeof data.mimeType === 'string' && typeof data.uri === 'string') {
      const { base64: _base64, ...metadata } = data;
      const content = ['image/png', 'image/jpeg', 'image/webp', 'image/gif'].includes(data.mimeType)
        ? { type: 'image' as const, data: data.base64, mimeType: data.mimeType }
        : { type: 'resource' as const, resource: { uri: data.uri, mimeType: data.mimeType, blob: data.base64 } };
      return { content: [content, { type: 'text' as const, text: JSON.stringify({ ok: true, data: metadata }) }], isError: false };
    }
  }
  return { content: [{ type: 'text' as const, text: JSON.stringify(result) }], isError: !result.ok };
}
