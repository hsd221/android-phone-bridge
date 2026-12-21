import { createHash, randomUUID } from 'node:crypto';
import { constants } from 'node:fs';
import { link, lstat, open, opendir, unlink, type FileHandle } from 'node:fs/promises';
import { join } from 'node:path';
import { z } from 'zod';
import { failure, toolInputs, validFileName, type ToolResult } from './protocol.js';

type ListArgs = z.infer<typeof toolInputs.phone_file_list>;
type TransferArgs = z.infer<typeof toolInputs.phone_file_transfer>;
const CHUNK_BYTES = 256 * 1024;
const HEADER_BYTES = 40;
const receipt = z.object({
  sizeBytes: z.number().int().nonnegative(), sha256: z.string().regex(/^[0-9a-f]{64}$/),
  thumbnail: z.boolean(), width: z.number().int().positive().optional(), height: z.number().int().positive().optional(),
}).strict();

class FileError extends Error {
  constructor(readonly code: string, message: string) { super(message); }
}
export function fileFailure(error: unknown): ToolResult {
  if (error instanceof FileError) return failure(error.code, error.message, error.code === 'BRIDGE_PROTOCOL_ERROR');
  switch ((error as NodeJS.ErrnoException).code) {
    case 'ENOENT': return failure('FILE_NOT_FOUND', 'Check the shared folder, parent folders and source filename');
    case 'EEXIST': return failure('FILE_EXISTS', 'Destination already exists. Choose a new filename');
    default: return failure('FILE_UNAVAILABLE', 'Cannot access the file in the Bridge shared folder');
  }
}
function protocolError(): never {
  throw new FileError('BRIDGE_PROTOCOL_ERROR', 'Invalid transfer frame or receipt. Check both destinations before retrying');
}
function tooLarge(): never {
  throw new FileError('FILE_TOO_LARGE', 'File exceeds the transfer limit');
}

// 逐级拒绝链接。收发目录由本机管理员指定，远端不能创建目录或链接。
async function directory(root: string, parts: string[]) {
  let path = root;
  for (const part of ['', ...parts]) {
    path = join(path, part);
    if (!(await lstat(path)).isDirectory()) throw new FileError('FILE_UNAVAILABLE', 'Expected a shared directory without symlinks');
  }
  return path;
}

export async function listFiles(root: string, args: ListArgs): Promise<ToolResult> {
  try {
    const dir = await directory(root, args.path?.split('/') ?? []);
    const entries = [];
    let skipped = 0;
    let nextOffset: number | null = null;
    for await (const entry of await opendir(dir)) {
      if (!validFileName(entry.name) || (!entry.isFile() && !entry.isDirectory())) continue;
      const stat = await lstat(join(dir, entry.name));
      if (!stat.isDirectory() && (!stat.isFile() || stat.nlink !== 1)) continue;
      if (skipped++ < args.offset) continue;
      if (entries.length === args.limit) { nextOffset = args.offset + args.limit; break; }
      entries.push({ name: entry.name, type: stat.isDirectory() ? 'directory' : 'file', sizeBytes: stat.isFile() ? stat.size : null });
    }
    return { ok: true, data: { side: args.side, path: args.path ?? '', entries, nextOffset } };
  } catch (error) { return fileFailure(error); }
}

/** 一次只处理一块。手机先获授权再发数据或请求下一块，空数据块标记结束。 */
export class FileTransfer {
  private readonly hash = createHash('sha256');
  private index = 0;
  private size = 0;
  private eof = false;
  private sourceSize = 0;
  private file?: FileHandle;
  private target = '';
  private temporary?: string;
  private active: Promise<Buffer> | undefined;

  constructor(private root: string, private args: TransferArgs & { maxBytes: number }) {}

  private async start() {
    const parts = this.args.bridgePath.split('/');
    const name = parts.pop()!;
    const parent = await directory(this.root, parts);
    this.target = join(parent, name);
    if (this.args.direction === 'phone_to_bridge') {
      // 尽早拒绝重名，最终写入时仍通过 link 防止并发覆盖。
      const existing = await lstat(this.target).catch((error: NodeJS.ErrnoException) => {
        if (error.code !== 'ENOENT') throw error;
      });
      if (existing) throw new FileError('FILE_EXISTS', 'Destination already exists. Choose a new filename');
      const temporary = join(parent, '.phone-bridge-' + randomUUID());
      this.file = await open(temporary, 'wx', 0o600);
      this.temporary = temporary;
    } else {
      const stat = await lstat(this.target);
      if (!stat.isFile() || stat.nlink !== 1) throw new FileError('FILE_UNAVAILABLE', 'Only regular files without links can be sent');
      this.file = await open(this.target, constants.O_RDONLY | (constants.O_NOFOLLOW ?? 0) | (constants.O_NONBLOCK ?? 0));
      const opened = await this.file.stat();
      if (!opened.isFile() || opened.nlink !== 1 || opened.dev !== stat.dev || opened.ino !== stat.ino) {
        throw new FileError('FILE_UNAVAILABLE', 'File changed while opening');
      }
      if (opened.size > this.args.maxBytes) tooLarge();
      this.sourceSize = opened.size;
    }
  }

  async exchange(frame: Buffer): Promise<Buffer> {
    if (this.active || this.eof || frame.length < HEADER_BYTES || frame.length > HEADER_BYTES + CHUNK_BYTES ||
        frame.readUInt32BE(36) !== this.index++) protocolError();
    this.active = this.chunk(frame);
    try { return await this.active; }
    finally { this.active = undefined; }
  }

  private async chunk(frame: Buffer) {
    const header = frame.subarray(0, HEADER_BYTES);
    const upload = this.args.direction === 'phone_to_bridge';
    if (!upload && frame.length !== HEADER_BYTES) protocolError();
    if (!this.file) await this.start();
    const file = this.file!;
    let data: Buffer;
    if (upload) {
      data = frame.subarray(HEADER_BYTES);
      if (this.size + data.length > this.args.maxBytes) tooLarge();
      if (data.length) await file.writeFile(data);
    } else {
      const buffer = Buffer.allocUnsafe(Math.min(CHUNK_BYTES, this.sourceSize - this.size + 1));
      const { bytesRead } = await file.read(buffer);
      if (this.size + bytesRead > this.sourceSize || (!bytesRead && this.size !== this.sourceSize)) {
        throw new FileError('FILE_UNAVAILABLE', 'Source size changed during transfer');
      }
      data = buffer.subarray(0, bytesRead);
    }
    this.size += data.length;
    this.hash.update(data);
    this.eof = data.length === 0;
    return upload ? header : Buffer.concat([header, data]);
  }

  private async verify(result: ToolResult): Promise<ToolResult> {
    const premature = !!this.active;
    try { if (this.active) await this.active; }
    finally { await this.file?.close(); }
    if (!result.ok) return result;
    const parsed = receipt.safeParse(result.data);
    if (premature || !this.eof || !parsed.success || parsed.data.sizeBytes !== this.size ||
        parsed.data.sha256 !== this.hash.digest('hex')) protocolError();
    const { direction, phonePath, bridgePath, onOversize, thumbnailMaxDimension = 1024 } = this.args;
    const { thumbnail, width, height } = parsed.data;
    if (thumbnail && (onOversize !== 'thumbnail' || !width || !height || Math.max(width, height) > thumbnailMaxDimension)) protocolError();
    if (this.temporary) await link(this.temporary, this.target);
    return { ok: true, data: { direction, phonePath, bridgePath, ...parsed.data, ...(thumbnail ? { mimeType: 'image/jpeg' } : {}) } };
  }

  async finish(result: ToolResult): Promise<ToolResult> {
    const outcome = await this.verify(result).catch(fileFailure);
    if (this.temporary) {
      try { await unlink(this.temporary); }
      catch { return failure('FILE_CLEANUP_FAILED', 'Check the Bridge shared folder for a temporary file before retrying', true); }
    }
    return outcome;
  }
}
