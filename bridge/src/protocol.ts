import { z } from 'zod';

export const PROTOCOL_VERSION = 1;
export const BRIDGE_VERSION = '0.3.1-pre.1';
export const packageName = z.string().regex(/^[a-zA-Z][\w]*(\.[\w]+)+$/).max(255);
const point = z.number().int().min(0).max(16384);
const path = z.array(z.array(point).length(2)).min(2).max(16)
  .refine(points => points.some(([x, y]) => x !== points[0]?.[0] || y !== points[0]?.[1]), 'A path must move');
const compact = z.boolean().optional();
const query = z.string().max(200).regex(/\S/).optional();
const waitMs = z.number().int().min(0).max(5000).optional();
const nodeTarget = { nodeId: z.string().min(1).max(100).optional(), target: query, waitMs };
function validTarget(v: { nodeId?: string | undefined; target?: string | undefined; waitMs?: number | undefined }) {
  return v.target === undefined ? v.waitMs === undefined : v.nodeId === undefined;
}
const mediaUriPattern = /^content:\/\/media\/external\/(images|video)\/media\/([1-9][0-9]{0,18})$/;
const mediaUri = z.string().max(80).regex(mediaUriPattern).refine(value => {
  const match = mediaUriPattern.exec(value);
  return match?.[0] === value && BigInt(match[2]!) <= 9223372036854775807n;
}, 'Media ID must fit a positive signed 64-bit integer');
export const toolInputs = {
  phone_status: z.object({ compact }).strict(),
  phone_device_info: z.object({}).strict(),
  phone_apps: z.object({ includeSystem: z.boolean().default(false), query, compact,
    limit: z.number().int().min(1).max(200).optional(), offset: z.number().int().min(0).max(100000).optional() }).strict(),
  phone_notifications: z.object({ maxItems: z.number().int().min(1).max(100).default(50), compact }).strict(),
  phone_clipboard: z.object({}).strict(),
  phone_set_clipboard: z.object({ text: z.string().max(10000) }).strict(),
  phone_media: z.object({ kind: z.enum(['images', 'videos', 'all']).default('all'), limit: z.number().int().min(1).max(100).default(50), compact }).strict(),
  phone_media_read: z.object({ uri: mediaUri, maxBytes: z.number().int().min(1).max(4194304).default(1048576) }).strict(),
  phone_unlock: z.object({}).strict(),
  phone_lock: z.object({}).strict(),
  phone_location: z.object({ timeoutMs: z.number().int().min(1000).max(20000).default(15000) }).strict(),
  phone_ui: z.object({ maxNodes: z.number().int().min(1).max(500).default(300), compact, query, waitMs,
    actionableOnly: z.boolean().optional() }).strict()
    .refine(v => v.waitMs === undefined || v.query !== undefined, 'waitMs requires query'),
  phone_screenshot: z.object({ maxDimension: z.number().int().min(256).max(1440).default(1080) }).strict(),
  phone_open_app: z.object({ packageName }).strict(),
  phone_tap: z.object({ packageName, ...nodeTarget, x: point.optional(), y: point.optional(),
    // Keep omitted durations off the wire so older APKs can still accept taps.
    durationMs: z.number().int().min(50).max(2000).optional() }).strict()
    .refine(v => validTarget(v) && (v.nodeId !== undefined || v.target !== undefined
      ? v.x === undefined && v.y === undefined : v.x !== undefined && v.y !== undefined),
    'Use one of nodeId, target or x+y. Only target supports waitMs'),
  phone_swipe: z.object({ packageName, fromX: point, fromY: point, toX: point, toY: point,
    durationMs: z.number().int().min(100).max(2000).default(400) }).strict(),
  phone_gesture: z.object({ packageName, path, secondPath: path.optional(),
    holdMs: z.number().int().min(0).max(2000).default(0),
    durationMs: z.number().int().min(100).max(3000).default(400) }).strict()
    .refine(v => !v.secondPath || v.path[0]?.[0] !== v.secondPath[0]?.[0] || v.path[0]?.[1] !== v.secondPath[0]?.[1],
      'Start fingers at distinct points'),
  phone_input: z.object({ packageName, text: z.string().max(10000), ...nodeTarget }).strict()
    .refine(validTarget, 'Use nodeId or target. Only target supports waitMs'),
  phone_back: z.object({ packageName }).strict(),
  phone_key: z.object({ key: z.enum(['HOME', 'BACK', 'ENTER', 'TAB']), packageName: packageName.optional() }).strict(),
} as const;
export type ToolName = keyof typeof toolInputs;
export const toolDescriptions: Record<ToolName, string> = {
  phone_status: 'Check connectivity, pause, screen, grants and Bridge tools. compact: connectivity, pause and screen only.',
  phone_device_info: 'Read model, Android, battery, display, locale and time zone.',
  phone_apps: 'Find launchable apps by label/package substring. compact: names and packages. Page with nextOffset.',
  phone_notifications: 'Read authorized notifications. compact keeps app, time and text.',
  phone_clipboard: 'Read clipboard text while unlocked. CLIPBOARD_UNAVAILABLE may mean empty or access denied.',
  phone_set_clipboard: 'Replace clipboard text.',
  phone_media: 'List recent shared media. compact omits paths and type; use uri for phone_media_read.',
  phone_media_read: 'Read a phone_media URI as an image or binary resource. Separate grant required. Oversize files fail.',
  phone_unlock: 'Unlock with local credentials only. Requires opt-in. Never retry automatically.',
  phone_lock: 'Request lock with separate grant. Check phone_status.screen for completion. Never replay uncertain actions.',
  phone_location: 'Request current location; may be approximate.',
  phone_ui: 'Read authorized UI. query matches text, description or viewId substring; waitMs waits for a match. compact omits defaults. IDs expire on next read, change or reconnect.',
  phone_screenshot: 'Capture authorized screen. Divide image x,y by scaleX,scaleY for physical pixels.',
  phone_open_app: 'Launch an authorized app.',
  phone_tap: 'Tap by nodeId, physical x+y or unique exact target (text, description or viewId; needs phone_ui). Node long press starts at 500 ms.',
  phone_swipe: 'Swipe in physical screen pixels.',
  phone_gesture: 'Trace [x,y] pixels continuously. holdMs for dragging, secondPath for pinch/zoom. Needs accessibility and its own grant.',
  phone_input: 'Set text without submitting. Use focus, nodeId or unique exact target as in phone_tap.',
  phone_back: 'Go back from the expected foreground app.',
  phone_key: 'Send a key. packageName asserts the foreground app. All windows need operation access. ENTER may submit.',
};
export const resultSchema = z.discriminatedUnion('ok', [
  z.object({ ok: z.literal(true), data: z.unknown() }).strict(),
  z.object({ ok: z.literal(false), error: z.object({ code: z.string().max(80), message: z.string().max(1000),
    outcomeUnknown: z.boolean().optional() }).strict() }).strict(),
]);
export type ToolResult = z.infer<typeof resultSchema>;
export function invalidArguments(error: z.ZodError): ToolResult {
  const messages = error.issues.slice(0, 3).map(issue => {
    const field = issue.path.join('.');
    const reason = issue.code === 'unrecognized_keys' ? 'Unknown argument' : issue.message;
    return field ? `${field}: ${reason}` : reason;
  });
  return failure('INVALID_ARGUMENT', messages.join('; ').slice(0, 500));
}
export function failure(code: string, message: string, outcomeUnknown = false): ToolResult {
  return { ok: false, error: { code, message, ...(outcomeUnknown ? { outcomeUnknown } : {}) } };
}
export function isTool(name: string): name is ToolName { return Object.hasOwn(toolInputs, name); }
export const isOperation = (name: ToolName) => ['phone_unlock', 'phone_lock', 'phone_open_app', 'phone_tap', 'phone_swipe', 'phone_gesture', 'phone_input', 'phone_back', 'phone_key', 'phone_set_clipboard'].includes(name);
export const bridgeInfo = () => ({ version: BRIDGE_VERSION, protocol: PROTOCOL_VERSION, supportedTools: Object.keys(toolInputs) });
