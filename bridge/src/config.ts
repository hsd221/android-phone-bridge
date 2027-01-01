import { readFileSync, writeFileSync } from 'node:fs';
import { dirname, isAbsolute, relative, resolve, sep } from 'node:path';
import { randomBytes } from 'node:crypto';
import { networkInterfaces } from 'node:os';
import { z } from 'zod';
import { inlineBytes } from './protocol.js';

const configSchema = z.object({
  host: z.string().default('127.0.0.1'),
  port: z.number().int().min(0).max(65535).default(8787),
  publicUrl: z.string().url(),
  harnessToken: z.string().min(32),
  stateFile: z.string().default('bridge-state.json'),
  transferDir: z.string().min(1).refine(value => value.trim() !== '').optional(),
  maxFileBytes: z.number().int().positive().optional(),
  defaultImageBytes: inlineBytes.optional(),
  requestTimeoutMs: z.number().int().min(1000).max(60000).default(30000),
  allowInsecureLan: z.boolean().default(false),
  // Optional (like behindProxy) so Config literals in scripts/tests that
  // predate the option still type-check; absent means off.
  trustTailnet: z.boolean().optional(),
  trustTailnetPeers: z.array(z.string()).optional(),
  behindProxy: z.boolean().optional(),
  tls: z.object({ certFile: z.string(), keyFile: z.string() }).strict().optional(),
}).strict();
export type Config = z.infer<typeof configSchema>;
/** Normalize an address for comparison: strip IPv4-mapped prefix, lowercase. */
export const bareIp = (ip: string | undefined) => (ip ?? '').replace(/^::ffff:/i, '').toLowerCase();
/** Tailscale assigns 100.64.0.0/10 (CGNAT) and fd7a:115c:a1e0::/48 (ULA). */
export const isTailnetIp = (ip: string | undefined) => {
  const address = bareIp(ip);
  const match = /^100\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(address);
  return (match !== null && Number(match[1]) >= 64 && Number(match[1]) <= 127
      && Number(match[2]) <= 255 && Number(match[3]) <= 255)
    || address.startsWith('fd7a:115c:a1e0:');
};
export const isLoopbackIp = (ip: string | undefined) => ['127.0.0.1', '::1'].includes(bareIp(ip));
/** Every address this host itself owns, plus loopback. Never trusted as a peer:
 *  a local app dialing the host's own tailnet address routes via `lo` with
 *  that address as its source, and no ACL sees local-to-local traffic. */
export function ownAddresses(): Set<string> {
  const own = new Set(['127.0.0.1', '::1']);
  for (const entries of Object.values(networkInterfaces())) {
    for (const entry of entries ?? []) own.add(bareIp(entry.address));
  }
  return own;
}
/** Exact peer-IP allowlist is the trust boundary, not the tailnet range:
 *  100.64.0.0/10 also covers carrier CGNAT and other VPNs, so range
 *  membership alone does not verify a specific WireGuard peer. */
export function isTrustedTailnetPeer(
  config: Pick<Config, 'trustTailnet' | 'trustTailnetPeers'>,
  remoteAddress: string | undefined,
  own: Set<string> = ownAddresses(),
): boolean {
  if (!config.trustTailnet || !remoteAddress) return false;
  const address = bareIp(remoteAddress);
  if (own.has(address) || !isTailnetIp(address)) return false;
  return (config.trustTailnetPeers ?? []).some(peer => bareIp(peer) === address);
}
export const loopback = (host: string) => ['localhost', '127.0.0.1', '::1', '[::1]'].includes(host);
function validateConfig(value: unknown): Config {
  const config = configSchema.parse(value);
  const url = new URL(config.publicUrl);
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.search || url.hash || url.pathname !== '/') {
    throw new Error('publicUrl must be an HTTP(S) origin without credentials, path, or query');
  }
  if (!config.allowInsecureLan && (url.protocol !== 'https:' && !loopback(url.hostname))) {
    throw new Error('Remote publicUrl requires HTTPS; allowInsecureLan is only for explicit development use');
  }
  if (config.behindProxy && url.protocol !== 'https:') {
    throw new Error('behindProxy requires an HTTPS publicUrl');
  }
  if (config.trustTailnet && config.behindProxy) {
    // Source addresses would be the proxy's, not the caller's, so peer
    // identity could no longer authenticate the harness.
    throw new Error('trustTailnet cannot be combined with behindProxy');
  }
  if (config.trustTailnet) {
    // Fail closed: range trust was removed, so an empty allowlist would
    // either trust nobody (broken) or, worse, be read as trust everybody.
    if (!config.trustTailnetPeers?.length) {
      throw new Error('trustTailnet requires trustTailnetPeers with at least one peer IP');
    }
    for (const peer of config.trustTailnetPeers) {
      if (!isTailnetIp(peer)) {
        throw new Error(`trustTailnetPeers entry is not a tailnet address: ${peer}`);
      }
    }
  }
  if (!config.tls && !loopback(config.host) && !config.allowInsecureLan && !config.behindProxy) {
    throw new Error('Bind plaintext to loopback behind a TLS proxy, configure tls, or explicitly set behindProxy');
  }
  return config;
}
export function loadConfig(path: string): Config {
  const config = validateConfig(JSON.parse(readFileSync(path, 'utf8')));
  const base = dirname(resolve(path));
  config.stateFile = resolve(base, config.stateFile);
  if (config.tls) {
    config.tls.certFile = resolve(base, config.tls.certFile);
    config.tls.keyFile = resolve(base, config.tls.keyFile);
  }
  if (config.transferDir) {
    config.transferDir = resolve(base, config.transferDir);
    const sensitive = [resolve(path), config.stateFile, config.tls?.certFile, config.tls?.keyFile];
    if (sensitive.some(file => {
      if (!file) return false;
      const path = relative(config.transferDir!, file);
      return !isAbsolute(path) && path !== '..' && !path.startsWith('..' + sep);
    })) {
      throw new Error('Use a dedicated transferDir separate from configuration, credentials and device state');
    }
  }
  return config;
}
/** CLI management stays inside the host/container when TLS terminates at a proxy. */
export function localBaseUrl(config: Config): string {
  if (config.tls) return config.publicUrl;
  const host = config.host === '0.0.0.0' ? '127.0.0.1' : config.host === '::' ? '::1' : config.host;
  return `http://${host.includes(':') && !host.startsWith('[') ? `[${host}]` : host}:${config.port}`;
}
export function initConfig(path: string, options: Partial<Pick<Config, 'host' | 'port' | 'publicUrl' | 'behindProxy' | 'allowInsecureLan' | 'trustTailnet' | 'trustTailnetPeers'>> = {}) {
  const config = validateConfig({ host: '127.0.0.1', port: 8787, publicUrl: 'http://127.0.0.1:8787',
    harnessToken: randomBytes(32).toString('base64url'), stateFile: 'bridge-state.json',
    requestTimeoutMs: 30000, allowInsecureLan: false, trustTailnet: false, trustTailnetPeers: [], ...options });
  writeFileSync(path, JSON.stringify(config, null, 2) + '\n', { flag: 'wx', mode: 0o600 });
}
