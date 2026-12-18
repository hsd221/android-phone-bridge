import { existsSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

function escapeRegExp(value) {
  return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

export function extractChangelogSection(markdown, version) {
  const headingPattern = new RegExp(`^## \\[${escapeRegExp(version)}\\](?:\\s+-.*)?$`);
  const lines = markdown.split(/\r?\n/);
  const start = lines.findIndex((line) => headingPattern.test(line.trim()));
  if (start === -1) return null;

  let end = lines.length;
  for (let i = start + 1; i < lines.length; i += 1) {
    if (/^## \[/.test(lines[i].trim())) {
      end = i;
      break;
    }
  }
  return lines.slice(start + 1, end).join('\n').trim() || null;
}

export function buildReleaseNotes(tag, rootDir = resolve(import.meta.dirname, '..')) {
  const rawVersion = tag.replace(/^v/, '');
  const baseVersion = rawVersion.replace(/-.*$/, '');
  const candidates = rawVersion === baseVersion ? [rawVersion] : [rawVersion, baseVersion];

  const sections = [];
  for (const [label, file] of [
    ['中文更新说明', 'CHANGELOG.zh-CN.md'],
    ['Release Notes (EN)', 'CHANGELOG.md'],
  ]) {
    const path = resolve(rootDir, file);
    if (!existsSync(path)) continue;
    const content = readFileSync(path, 'utf8');
    let matched = null;
    for (const candidate of candidates) {
      matched = extractChangelogSection(content, candidate);
      if (matched) break;
    }
    if (matched) {
      sections.push(`## ${label} (${tag})\n\n${matched}`);
    }
  }

  return sections.join('\n\n---\n\n');
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const tag = process.argv[2];
  if (!tag) {
    console.error('Usage: node scripts/build-release-notes.mjs <tag>');
    process.exit(1);
  }
  const output = buildReleaseNotes(tag);
  if (output) {
    process.stdout.write(`${output}\n`);
  }
}
