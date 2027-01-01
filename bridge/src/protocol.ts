import { z } from 'zod';

export const PROTOCOL_VERSION = 1;
export const BRIDGE_VERSION = '0.4.2-pre.2';
export const WS_PAYLOAD_BYTES = 12 * 1024 * 1024;
// 给 Base64、JSON 转义和元数据保留空间。大文件走分块传输。
export const inlineBytes = z.number().int().min(1).max(WS_PAYLOAD_BYTES * 2 / 3);
const imageOptions = {
  onOversize: z.enum(['error', 'thumbnail']).optional(),
  thumbnailMaxDimension: z.number().int().min(1).max(2048).optional(),
};
const validImageOptions = (v: { thumbnailMaxDimension?: number | undefined; onOversize?: string | undefined }) =>
  v.thumbnailMaxDimension === undefined || v.onOversize === 'thumbnail';
export function validFileName(value: string): boolean {
  return value.length > 0 && value.length <= 255 && !/[<>:"/\\|?*\x00-\x1f\x7f]|[. ]$/u.test(value)
    && !/^(con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])(?:\.|$)/i.test(value)
    && !value.startsWith('.phone-bridge-') && Buffer.from(value).toString() === value;
}
const filePath = z.string().min(1).max(1024).refine(path => {
  const parts = path.split('/');
  return parts.length <= 32 && parts.every(validFileName);
}, 'Use a relative path within the shared folder');
export const packageName = z.string().regex(/^[a-zA-Z][\w]*(\.[\w]+)+$/).max(255);
const point = z.number().int().min(0).max(16384);
const path = z.array(z.array(point).length(2)).min(2).max(16)
  .refine(points => points.some(([x, y]) => x !== points[0]?.[0] || y !== points[0]?.[1]), 'A path must move');
const compact = z.boolean().optional();
// JSON Schema 的 maxLength 按码点计数，手机及既有输入通道则以 UTF-16 代码单元为上限。
const androidString = (max: number) => z.string().max(max)
  .refine(value => value.length <= max, `Use at most ${max} UTF-16 code units`);
const inputText = androidString(10000);
const query = androidString(200).min(1).refine(value => /[^\s\u001c-\u001f]/.test(value), 'Provide nonblank text').optional();
const waitMs = z.number().int().min(0).max(5000).optional();
const waitForStableMs = z.number().int().min(1).max(4999).optional()
  .describe('Require unchanged UI and bounds for this long. Must be below waitMs (default 5000 when set).');
type UiTiming = { waitMs?: number | undefined; waitForStableMs?: number | undefined };
const validTiming = (v: UiTiming) => v.waitForStableMs === undefined || v.waitForStableMs < (v.waitMs ?? 5000);
const invalidTiming = 'waitForStableMs must be shorter than waitMs';
const nodeTarget = {
  nodeId: androidString(100).min(1).optional().describe('Latest phone_ui only.'),
  target: query.describe('Unique exact text/description/viewId, case-sensitive.'),
  waitMs: waitMs.describe('Requires target. Fixed delay via phone_batch.'),
  waitForStableMs: waitForStableMs.describe('Requires target. Wait for stable bounds and state. Must be below waitMs (default 5000).'),
};
function validTarget(v: UiTiming & { nodeId?: string | undefined; target?: string | undefined }) {
  return v.target === undefined ? v.waitMs === undefined && v.waitForStableMs === undefined : v.nodeId === undefined;
}
const mediaUriPattern = /^content:\/\/media\/external\/(images|video)\/media\/([1-9][0-9]{0,18})$/;
const mediaUri = z.string().max(80).regex(mediaUriPattern).refine(value => {
  const match = mediaUriPattern.exec(value);
  return match?.[0] === value && BigInt(match[2]!) <= 9223372036854775807n;
}, 'Media ID must fit a positive signed 64-bit integer').describe('Copy uri from phone_media.');
// MCP 端保留省略的上限，由常驻 Bridge 决定是否应用 defaultImageBytes。
export const mediaReadInput = z.object({ uri: mediaUri, maxBytes: inlineBytes.optional(), ...imageOptions }).strict()
  .refine(v => validImageOptions(v) && (v.onOversize !== 'thumbnail' || v.uri.includes('/images/')), 'Thumbnail options require an image and onOversize=thumbnail');
const singleInputs = {
  phone_status: z.object({ compact }).strict(),
  phone_device_info: z.object({}).strict(),
  phone_apps: z.object({ includeSystem: z.boolean().default(false).describe('Enable for preinstalled apps.'), query, compact,
    limit: z.number().int().min(1).max(200).optional(), offset: z.number().int().min(0).max(100000).optional() }).strict(),
  phone_notifications: z.object({ maxItems: z.number().int().min(1).max(100).default(50), compact }).strict(),
  phone_clipboard: z.object({}).strict(),
  phone_set_clipboard: z.object({ text: inputText }).strict(),
  phone_media: z.object({ kind: z.enum(['images', 'videos', 'all']).default('all'), limit: z.number().int().min(1).max(100).default(50), compact }).strict(),
  phone_media_read: mediaReadInput.safeExtend({ maxBytes: inlineBytes.default(1048576) }),
  phone_file_list: z.object({ side: z.enum(['phone', 'bridge']), path: filePath.optional().describe('Relative subfolder. Omit path entirely for root.'),
    limit: z.number().int().min(1).max(100).default(50), offset: z.number().int().min(0).max(100000).default(0) }).strict(),
  phone_file_transfer: z.object({ direction: z.enum(['phone_to_bridge', 'bridge_to_phone']),
    phonePath: filePath, bridgePath: filePath, maxBytes: z.number().int().positive().optional(), ...imageOptions }).strict()
    .refine(v => validImageOptions(v) && (v.onOversize !== 'thumbnail' || v.direction === 'phone_to_bridge'),
      'Thumbnail options require phone_to_bridge and onOversize=thumbnail'),
  phone_unlock: z.object({}).strict(),
  phone_lock: z.object({}).strict(),
  phone_location: z.object({ timeoutMs: z.number().int().min(1000).max(20000).default(15000) }).strict(),
  phone_ui: z.object({ maxNodes: z.number().int().min(1).max(500).default(300), compact,
    query: query.describe('Case-insensitive substring of text, description or viewId.'),
    waitMs: waitMs.describe('Timeout for query or waitForStableMs. Fixed delay via phone_batch.'),
    waitForStableMs,
    collapseContainers: z.boolean().optional().describe('Skip plain layout wrappers, keeping their children and controls with state.'),
    actionableOnly: z.boolean().optional().describe('Enabled interactive nodes only. Works with textOnly.') }).strict()
    .refine(v => v.waitMs === undefined || v.query !== undefined || v.waitForStableMs !== undefined, 'waitMs requires query or waitForStableMs')
    .refine(validTiming, invalidTiming),
  phone_screenshot: z.object({ maxDimension: z.number().int().min(256).max(1440).default(1080),
    retryOnUiChange: z.boolean().optional().describe('On UI_CHANGED, discard the frame and retry once in the same authorized app and window.'),
    maxBytes: inlineBytes.optional(), ...imageOptions }).strict()
    .refine(validImageOptions, 'thumbnailMaxDimension requires onOversize=thumbnail'),
  phone_open_app: z.object({ packageName }).strict(),
  phone_tap: z.object({ packageName, ...nodeTarget, x: point.optional(), y: point.optional(),
    allowClickableParent: z.boolean().optional().describe('Short target taps only. Use the nearest clickable ancestor if the matching label cannot be tapped.'),
    // Keep omitted durations off the wire so older APKs can still accept taps.
    durationMs: z.number().int().min(50).max(2000).optional() }).strict()
    .refine(v => validTarget(v) && (v.nodeId !== undefined || v.target !== undefined
      ? v.x === undefined && v.y === undefined : v.x !== undefined && v.y !== undefined),
    'Use one of nodeId, target or x+y. Only target supports waits')
    .refine(v => v.allowClickableParent === undefined || (v.target !== undefined && (v.durationMs ?? 50) < 500),
      'allowClickableParent requires target and durationMs below 500')
    .refine(validTiming, invalidTiming),
  phone_swipe: z.object({ packageName, fromX: point, fromY: point, toX: point, toY: point,
    durationMs: z.number().int().min(100).max(2000).default(400) }).strict(),
  phone_gesture: z.object({ packageName, path, secondPath: path.optional(),
    holdMs: z.number().int().min(0).max(2000).default(0),
    durationMs: z.number().int().min(100).max(3000).default(400) }).strict()
    .refine(v => !v.secondPath || v.path[0]?.[0] !== v.secondPath[0]?.[0] || v.path[0]?.[1] !== v.secondPath[0]?.[1],
      'Start fingers at distinct points'),
  phone_input: z.object({ packageName, text: inputText, ...nodeTarget }).strict()
    .refine(validTarget, 'Use nodeId or target. Only target supports waits')
    .refine(validTiming, invalidTiming),
  phone_back: z.object({ packageName }).strict(),
  phone_key: z.object({ key: z.enum(['HOME', 'BACK', 'ENTER', 'TAB']), packageName: packageName.optional() }).strict(),
} as const;
type SingleTool = keyof typeof singleInputs;
const operationTools = new Set<SingleTool>(['phone_unlock', 'phone_lock', 'phone_open_app', 'phone_tap', 'phone_swipe',
  'phone_gesture', 'phone_input', 'phone_back', 'phone_key', 'phone_set_clipboard', 'phone_file_transfer']);
const batchTools = (Object.keys(singleInputs) as SingleTool[]).filter(name =>
  !['phone_lock', 'phone_unlock', 'phone_file_list', 'phone_file_transfer'].includes(name));
const stepCondition = z.object({
  query: query.describe('Visible text, description or viewId substring, ignoring case.'),
  target: query.describe('One exact enabled label or viewId. No click required.'),
  waitMs: waitMs.describe('0 checks once. Defaults to 0, or 5000 with waitForStableMs.'),
  waitForStableMs,
}).strict().refine(v => !(v.query && v.target) && Boolean(v.query || v.target || v.waitForStableMs),
  'Use query or target, or waitForStableMs alone').refine(validTiming, invalidTiming);
// MCP 可以扩展步骤的展示选项。两种入口共用同一套批次预检和副作用限制。
export const batchInputFor = (inputs: Record<SingleTool, z.ZodObject>) => z.object({
  mode: z.enum(['sequence', 'parallel']).default('sequence'),
  packageName: packageName.optional(),
  steps: z.array(z.object({
    tool: z.enum(batchTools),
    args: z.record(z.string(), z.unknown()).optional().describe('Tool inputs only. No step references.'),
    delayMs: z.number().int().min(0).max(5000).optional().describe('Pause before step, outside args.'),
    waitFor: stepCondition.optional().describe('Sequence only, phone_ui required. After delayMs, check query, target or stability alone. Failure stops before this step.'),
  }).strict()).min(1).max(8),
}).strict().superRefine((batch, ctx) => {
  if (batch.steps.length > 8) return;
  const seen = new Set<SingleTool>();
  let binary = false;
  let stale = false;
  for (const [i, step] of batch.steps.entries()) {
    const { tool } = step;
    const schema = inputs[tool];
    const reject = (message: string) => ctx.addIssue({ code: 'custom', path: ['steps', i], message });
    if (batch.mode === 'parallel' && (operationTools.has(tool) || seen.has(tool) || step.delayMs !== undefined || step.waitFor)) {
      reject('Parallel steps must be distinct reads without delayMs or waitFor');
    }
    seen.add(tool);
    if (tool === 'phone_media_read' || tool === 'phone_screenshot') {
      if (binary) reject('Use at most one binary result per batch');
      binary = true;
    }
    const args = { ...(batch.packageName && 'packageName' in schema.shape ? { packageName: batch.packageName } : {}), ...step.args };
    if (step.waitFor) stale = true;
    if (stale && 'nodeId' in args) reject('Use target after waitFor, a UI read or an operation');
    if (tool === 'phone_ui' || operationTools.has(tool)) stale = true;
    const parsed = schema.safeParse(args);
    if (!parsed.success) {
      const issue = parsed.error.issues[0]!;
      ctx.addIssue({ ...issue, path: ['steps', i, 'args', ...issue.path],
        message: issue.code === 'unrecognized_keys' ? 'Unknown argument' : issue.message });
    }
  }
});
const batchInput = batchInputFor(singleInputs);
export type BatchArgs = z.infer<typeof batchInput>;
export const toolInputs = { ...singleInputs, phone_batch: batchInput } as const;
export type ToolName = keyof typeof toolInputs;
// 仅用于已通过对应 schema 校验的参数，空对象工具的推断类型也允许用任意字符串索引。
export function isBatchInput(args: z.infer<(typeof toolInputs)[ToolName] | typeof mediaReadInput>): args is BatchArgs {
  return 'steps' in args && Array.isArray(args.steps);
}
const thumbnail = 'onOversize=thumbnail (thumbnailMaxDimension default 1024)';
export const toolDescriptions: Record<ToolName, string> = {
  phone_status: 'Connection, pauses and lock by default. Battery via phone_device_info.',
  phone_device_info: 'Battery, model, Android, display pixels, locale, timezone.',
  phone_apps: 'Search launchable apps by label/package substring. Page with offset=nextOffset.',
  phone_notifications: 'Active notifications from allowed apps.',
  phone_clipboard: 'Read while unlocked. Unavailable may mean empty or denied.',
  phone_set_clipboard: 'Replace clipboard text.',
  phone_media: 'Recent metadata and URIs for phone_media_read.',
  phone_media_read: `Read image/video content. Only oversized images support ${thumbnail}.`,
  phone_file_list: 'List a shared folder. Page with offset=nextOffset.',
  phone_file_transfer: `Copy between shared folders. Both relative paths need filenames. No overwrite/retry. Oversized phone_to_bridge images support ${thumbnail}.`,
  phone_unlock: 'Opt-in unlock with local credentials only. Never retry automatically.',
  phone_lock: 'Separate grant. Verify phone_status.screen. Never replay uncertain actions.',
  phone_location: 'Current coordinates and accuracy, possibly approximate.',
  phone_ui: 'Foreground UI, no app argument. Text only → textOnly=true. Controls, coordinates or flags → compact=true. Use compact=false only if every raw field is requested. IDs expire on reread/change/reconnect.',
  phone_screenshot: `Screenshot. Touch pixels are round(x/scaleX), round(y/scaleY). Over maxBytes use ${thumbnail}.`,
  phone_open_app: 'Launch an authorized packageName from phone_apps.',
  phone_tap: 'Choose one of target (phone_ui grant, no prior read), nodeId or physical x+y. durationMs holds coordinates (default 50), long-clicks nodes at ≥500 ms.',
  phone_swipe: 'Straight swipe in physical pixels from (fromX,fromY) to (toX,toY).',
  phone_gesture: 'Moving [x,y] pixel paths with distinct starts. holdMs for drag, secondPath for pinch. Requires accessibility and own grant.',
  phone_input: 'Type without submitting. Focus needs only packageName and text. Or add target (phone_ui grant) or nodeId.',
  phone_back: 'Back from expected foreground app.',
  phone_key: 'packageName checks foreground. All windows need operation access. ENTER may submit.',
  phone_batch: 'Share packageName. Sequence stops on error. Guard a step with waitFor before acting. Parallel distinct reads only, no delayMs or waitFor. After phone_ui/waitFor/actions use target, never nodeId. One phone_screenshot or phone_media_read max. Never replay.',
};
const errorFields = {
  code: z.string().max(80), message: z.string().max(1000), outcomeUnknown: z.boolean().optional(),
  reason: z.enum(['DISABLED', 'ENABLED_BUT_DISCONNECTED', 'SETTING_UNREADABLE', 'DISCONNECTED_DURING_OPERATION']).optional(),
};
const success = z.object({ ok: z.literal(true), data: z.unknown() }).strict();
const batchResults = z.object({ results: z.array(z.discriminatedUnion('ok', [
  success.extend({ data: z.record(z.string(), z.unknown()) }), z.object({ ok: z.literal(false), error: z.object(errorFields).strict() }).strict(),
])).min(1).max(8) }).strict();
export const resultSchema = z.discriminatedUnion('ok', [
  success,
  z.object({ ok: z.literal(false), error: z.object({ ...errorFields,
    step: z.number().int().min(1).max(8).optional(), results: batchResults.shape.results.optional() }).strict() }).strict(),
]);
export type ToolResult = z.infer<typeof resultSchema>;
function argumentMessage(error: z.ZodError) {
  return error.issues.slice(0, 3).map(issue => {
    const field = issue.path.join('.');
    const reason = issue.code === 'unrecognized_keys' ? 'Unknown argument' : issue.message;
    return field ? `${field}: ${reason}` : reason;
  }).join('; ');
}
export function invalidArguments(error: z.ZodError, message = argumentMessage(error)): ToolResult {
  const [key, index] = error.issues[0]?.path ?? [];
  const step = key === 'steps' && typeof index === 'number' && index < 8 ? { step: index + 1 } : {};
  return { ok: false, error: { code: 'INVALID_ARGUMENT', message: message.slice(0, 500), ...step } };
}
export function failure(code: string, message: string, outcomeUnknown = false): ToolResult {
  return { ok: false, error: { code, message, ...(outcomeUnknown ? { outcomeUnknown } : {}) } };
}
export function isTool(name: string): name is ToolName { return Object.hasOwn(toolInputs, name); }
export function isOperation(name: ToolName, args?: unknown): boolean {
  if (name !== 'phone_batch') return operationTools.has(name);
  // 目录保守标为操作；请求断开时仅对实际含操作的批次标记结果未知。
  const steps = (args as BatchArgs | undefined)?.steps;
  return !Array.isArray(steps) || steps.some(step => !step || !Object.hasOwn(singleInputs, step.tool) || operationTools.has(step.tool));
}
export const bridgeInfo = () => ({ version: BRIDGE_VERSION, protocol: PROTOCOL_VERSION, supportedTools: Object.keys(toolInputs) });

/** 将结果与原始步骤一一对应。顺序调用只允许成功前缀和首个失败，并发读取必须有完整回执。 */
export function mapBatchResult(batch: BatchArgs, result: ToolResult,
  project: (step: BatchArgs['steps'][number], data: Record<string, unknown>) => Record<string, unknown> | undefined): ToolResult {
  const invalid = () => failure('BRIDGE_PROTOCOL_ERROR', 'Invalid batch response. Do not repeat actions', isOperation('phone_batch', batch));
  if (!result.ok && !result.error.results) return (result.error.step ?? 0) > batch.steps.length ? invalid() : result;
  const parsed = batchResults.safeParse(result.ok ? result.data : { results: result.error.results });
  if (!parsed.success) return invalid();
  const { results } = parsed.data;
  const failed = results.findIndex(item => !item.ok);
  if (result.ok) {
    if (failed >= 0) return invalid();
  } else {
    const item = results[failed];
    if (!item || item.ok || result.error.step !== failed + 1 || result.error.code !== item.error.code) return invalid();
  }
  const expected = result.ok || batch.mode === 'parallel' ? batch.steps.length : failed + 1;
  if (results.length !== expected || results.length > batch.steps.length) return invalid();
  for (const [index, item] of results.entries()) {
    if (!item.ok) continue;
    const data = project(batch.steps[index]!, item.data);
    if (!data) return invalid();
    item.data = data;
  }
  if (result.ok) return { ok: true, data: { results } };
  const unknown = results.some(item => !item.ok && item.error.outcomeUnknown);
  return { ok: false, error: { ...result.error, results, ...(unknown ? { outcomeUnknown: true } : {}) } };
}
