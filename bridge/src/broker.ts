import { randomUUID } from 'node:crypto';
import WebSocket from 'ws';
import { z } from 'zod';
import { FileTransfer, fileFailure, listFiles } from './files.js';
import type { Config } from './config.js';
import { bridgeInfo, failure, invalidArguments, isBatchInput, isOperation, mapBatchResult, resultSchema, toolInputs,
  type BatchArgs, type ToolName, type ToolResult } from './protocol.js';

type Pending = { socket: WebSocket; operation: boolean; fullStatus: boolean; batch: BatchArgs | undefined;
  transfer: FileTransfer | undefined;
  resolve: (result: ToolResult) => void; timer: NodeJS.Timeout; cleanup: () => void };

export class PhoneBroker {
  private socket: WebSocket | undefined;
  private deviceId: string | undefined;
  private ready = false;
  private pending = new Map<string, Pending>();
  constructor(private timeoutMs: number, private files: Pick<Config, 'transferDir' | 'maxFileBytes' | 'defaultImageBytes'> = {}) {}
  get online() { return this.ready && this.socket?.readyState === WebSocket.OPEN; }
  attach(socket: WebSocket, deviceId: string) {
    this.disconnect('CONNECTION_REPLACED', 'Phone reconnected; requests were not replayed');
    this.socket = socket;
    this.deviceId = deviceId;
    this.ready = false;
    // 校验规则绑定本次连接的设备，每条回执仍须独立验证。
    const helloSchema = z.object({ type: z.literal('hello'), protocol: z.literal(1), deviceId: z.literal(deviceId) }).passthrough();
    const receiptSchema = z.object({ type: z.literal('result'), id: z.string().uuid(), deviceId: z.literal(deviceId), result: resultSchema }).strict();
    const helloTimer = setTimeout(() => socket.close(1008, 'Hello required'), 10000);
    socket.on('message', (raw, binary) => {
      try {
        if (socket !== this.socket) return;
        if (binary) {
          if (!this.ready || !Buffer.isBuffer(raw) || raw.length < 40) throw new Error('Invalid file frame');
          const id = raw.toString('utf8', 0, 36);
          const pending = this.pending.get(id);
          if (!pending) return; // 取消后到达的块
          if (pending.socket !== socket || !pending.transfer) throw new Error('Unexpected file frame');
          void pending.transfer.exchange(raw).then(reply => {
            if (this.pending.get(id) === pending && socket.readyState === WebSocket.OPEN) socket.send(reply);
          }).catch(error => {
            if (this.pending.get(id) !== pending) return;
            if (socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify({ type: 'cancel', id }));
            this.finish(id, fileFailure(error));
          });
          return;
        }
        const message: unknown = JSON.parse(raw.toString());
        if (helloSchema.safeParse(message).success) {
          this.ready = true; clearTimeout(helloTimer);
          socket.send(JSON.stringify({ type: 'ready', protocol: 1, deviceId }));
          return;
        }
        if (!this.ready || socket !== this.socket) return;
        const parsed = receiptSchema.parse(message);
        const pending = this.pending.get(parsed.id);
        if (!pending || pending.socket !== socket) return;
        this.finish(parsed.id, parsed.result);
      } catch { socket.close(1008, 'Invalid protocol message'); }
    });
    socket.on('close', () => {
      clearTimeout(helloTimer);
      if (this.socket === socket) this.disconnect('PHONE_OFFLINE', 'Phone disconnected; requests were not replayed');
    });
    socket.on('error', () => socket.terminate());
  }
  async call(tool: ToolName, args: unknown, signal?: AbortSignal, acceptErrorReason = true): Promise<ToolResult> {
    const parsed = toolInputs[tool].safeParse(args);
    if (!parsed.success) return invalidArguments(parsed.error);
    const fullStatus = tool === 'phone_status' && !('compact' in parsed.data && parsed.data.compact);
    const batch = isBatchInput(parsed.data) ? parsed.data : undefined;
    const { transferDir, maxFileBytes = 64 * 1024 * 1024, defaultImageBytes } = this.files;
    if (defaultImageBytes !== undefined) {
      if (batch) {
        for (const step of batch.steps) {
          if (usesImageDefault(step.tool, step.args)) step.args = { ...step.args, maxBytes: defaultImageBytes };
        }
      } else if (usesImageDefault(tool, args)) Object.assign(parsed.data, { maxBytes: defaultImageBytes });
    }
    const operation = isOperation(tool, parsed.data);
    if (batch) {
      const minimum = batch.steps.reduce((time, step) => {
        const stable = typeof step.args?.waitForStableMs === 'number' ? step.args.waitForStableMs : 0;
        return batch.mode === 'parallel' ? Math.max(time, stable)
          : time + (step.delayMs ?? 0) + (step.waitFor?.waitForStableMs ?? 0) + stable;
      }, 0);
      if (minimum >= this.timeoutMs) return failure('INVALID_ARGUMENT', 'Delays and stability waits exceed the request deadline');
    }
    const socket = this.socket;
    if (!this.online || !socket || !this.deviceId) return tool === 'phone_status'
      ? { ok: true, data: { connected: false, ...(fullStatus ? { bridge: bridgeInfo() } : {}) } }
      : failure('PHONE_OFFLINE', 'The paired phone is not connected');
    if (signal?.aborted) return failure('CANCELLED', 'Harness cancelled the request');
    if (this.pending.size >= 8) return failure('BUSY', 'Phone request queue is full');
    const list = tool === 'phone_file_list' && isFileList(parsed.data) && parsed.data.side === 'bridge' ? parsed.data : undefined;
    if ((list || tool === 'phone_file_transfer') && !transferDir) {
      return failure('FILE_TRANSFER_DISABLED', 'Configure a dedicated transferDir on the Bridge');
    }
    let transfer: FileTransfer | undefined;
    if (tool === 'phone_file_transfer' && isTransfer(parsed.data)) {
      const maxBytes = Math.min(parsed.data.maxBytes ?? maxFileBytes, maxFileBytes);
      parsed.data.maxBytes = maxBytes;
      transfer = new FileTransfer(transferDir!, { ...parsed.data, maxBytes });
    }
    const id = randomUUID();
    const issuedAt = Date.now();
    // 旧版 Bridge 和 stdio 都严格校验错误字段。只在接收方支持时让手机附带 reason。
    const request = JSON.stringify({ type: 'request', protocol: 1, deviceId: this.deviceId, id, issuedAt,
      ...(acceptErrorReason && { acceptErrorReason: true }),
      expiresAt: issuedAt + this.timeoutMs, tool, args: parsed.data });
    if (request.length > 65536) return failure('INVALID_ARGUMENT', 'Phone request is too large. Shorten the batch or text');
    const result = await new Promise<ToolResult>(resolve => {
      const cancel = () => {
        if (socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify({ type: 'cancel', id }));
        this.finish(id, failure('CANCELLED', 'Harness cancelled; an already dispatched action may have run', operation));
      };
      const timer = setTimeout(() => {
        if (socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify({ type: 'cancel', id }));
        this.finish(id, failure('TIMEOUT', 'Phone did not finish before the deadline; do not automatically retry actions', operation));
      }, this.timeoutMs);
      this.pending.set(id, { socket, operation, fullStatus, batch, transfer, resolve, timer, cleanup: () => signal?.removeEventListener('abort', cancel) });
      signal?.addEventListener('abort', cancel, { once: true });
      socket.send(request, error => {
        if (error) this.finish(id, failure('PHONE_OFFLINE', 'Request delivery failed', operation));
      });
    });
    if (transfer) return transfer.finish(result);
    if (list && result.ok) return listFiles(transferDir!, list);
    return result;
  }
  disconnect(code = 'REVOKED', message = 'Phone identity was revoked') {
    const socket = this.socket;
    this.socket = undefined;
    this.ready = false;
    for (const [id, pending] of this.pending) this.finish(id, failure(code, message, pending.operation));
    if (socket && socket.readyState < WebSocket.CLOSING) socket.close(4001, code);
  }
  private finish(id: string, result: ToolResult) {
    const pending = this.pending.get(id);
    if (!pending) return;
    clearTimeout(pending.timer);
    pending.cleanup();
    this.pending.delete(id);
    if (pending.batch) {
      pending.resolve(mapBatchResult(pending.batch, result, (step, data) =>
        step.tool === 'phone_status' && step.args?.compact === false ? { ...data, bridge: bridgeInfo() } : data));
      return;
    }
    pending.resolve(pending.fullStatus && result.ok && result.data !== null && typeof result.data === 'object'
      ? { ok: true, data: { ...result.data, bridge: bridgeInfo() } } : result);
  }
}

type ToolArgs = z.infer<(typeof toolInputs)[ToolName]>;
function usesImageDefault(tool: ToolName, args: unknown): boolean {
  const input = args as Record<string, unknown> | undefined;
  return input?.maxBytes === undefined && (tool === 'phone_screenshot' ||
    (tool === 'phone_media_read' && typeof input?.uri === 'string' && input.uri.includes('/images/')));
}
function isFileList(args: ToolArgs): args is z.infer<typeof toolInputs.phone_file_list> {
  return 'side' in args;
}
function isTransfer(args: ToolArgs): args is z.infer<typeof toolInputs.phone_file_transfer> {
  return 'direction' in args;
}
