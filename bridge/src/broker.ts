import { randomUUID } from 'node:crypto';
import WebSocket from 'ws';
import { z } from 'zod';
import { bridgeInfo, failure, invalidArguments, isBatchInput, isOperation, mapBatchResult, resultSchema, toolInputs,
  type BatchArgs, type ToolName, type ToolResult } from './protocol.js';

type Pending = { socket: WebSocket; operation: boolean; fullStatus: boolean; batch: BatchArgs | undefined;
  resolve: (result: ToolResult) => void; timer: NodeJS.Timeout; cleanup: () => void };

export class PhoneBroker {
  private socket: WebSocket | undefined;
  private deviceId: string | undefined;
  private ready = false;
  private pending = new Map<string, Pending>();
  constructor(private timeoutMs: number) {}
  get online() { return this.ready && this.socket?.readyState === WebSocket.OPEN; }
  attach(socket: WebSocket, deviceId: string) {
    this.disconnect('CONNECTION_REPLACED', 'Phone reconnected; requests were not replayed');
    this.socket = socket;
    this.deviceId = deviceId;
    this.ready = false;
    const helloTimer = setTimeout(() => socket.close(1008, 'Hello required'), 10000);
    socket.on('message', raw => {
      try {
        if (socket !== this.socket) return;
        const message: unknown = JSON.parse(raw.toString());
        const hello = z.object({ type: z.literal('hello'), protocol: z.literal(1), deviceId: z.literal(deviceId) }).passthrough().safeParse(message);
        if (hello.success) {
          this.ready = true; clearTimeout(helloTimer);
          socket.send(JSON.stringify({ type: 'ready', protocol: 1, deviceId }));
          return;
        }
        if (!this.ready || socket !== this.socket) return;
        const parsed = z.object({ type: z.literal('result'), id: z.string().uuid(), deviceId: z.literal(deviceId), result: resultSchema }).strict().parse(message);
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
  async call(tool: ToolName, args: unknown, signal?: AbortSignal): Promise<ToolResult> {
    const parsed = toolInputs[tool].safeParse(args);
    if (!parsed.success) return invalidArguments(parsed.error);
    const fullStatus = tool === 'phone_status' && !('compact' in parsed.data && parsed.data.compact);
    const batch = isBatchInput(parsed.data) ? parsed.data : undefined;
    const operation = isOperation(tool, parsed.data);
    if (batch && batch.steps.reduce((total, step) => total + (step.delayMs ?? 0), 0) >= this.timeoutMs) {
      return failure('INVALID_ARGUMENT', 'Step delays exceed the request deadline');
    }
    const socket = this.socket;
    if (!this.online || !socket || !this.deviceId) return tool === 'phone_status'
      ? { ok: true, data: { connected: false, ...(fullStatus ? { bridge: bridgeInfo() } : {}) } }
      : failure('PHONE_OFFLINE', 'The paired phone is not connected');
    if (signal?.aborted) return failure('CANCELLED', 'Harness cancelled the request');
    if (this.pending.size >= 8) return failure('BUSY', 'Phone request queue is full');
    const id = randomUUID();
    const issuedAt = Date.now();
    const request = JSON.stringify({ type: 'request', protocol: 1, deviceId: this.deviceId, id, issuedAt,
      expiresAt: issuedAt + this.timeoutMs, tool, args: parsed.data });
    if (request.length > 65536) return failure('INVALID_ARGUMENT', 'Phone request is too large. Shorten the batch or text');
    return new Promise(resolve => {
      const cancel = () => {
        if (socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify({ type: 'cancel', id }));
        this.finish(id, failure('CANCELLED', 'Harness cancelled; an already dispatched action may have run', operation));
      };
      const timer = setTimeout(() => {
        if (socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify({ type: 'cancel', id }));
        this.finish(id, failure('TIMEOUT', 'Phone did not finish before the deadline; do not automatically retry actions', operation));
      }, this.timeoutMs);
      this.pending.set(id, { socket, operation, fullStatus, batch, resolve, timer, cleanup: () => signal?.removeEventListener('abort', cancel) });
      signal?.addEventListener('abort', cancel, { once: true });
      socket.send(request, error => {
        if (error) this.finish(id, failure('PHONE_OFFLINE', 'Request delivery failed', operation));
      });
    });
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
