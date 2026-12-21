import assert from 'node:assert/strict';
import { test } from 'node:test';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { initConfig, loadConfig } from '../src/config.js';

test('init creates unpredictable credentials without overwriting existing configuration', () => {
  const dir = mkdtempSync(join(tmpdir(), 'phone-config-test-'));
  try {
    const one = join(dir, 'one.json'); const two = join(dir, 'two.json');
    initConfig(one); initConfig(two);
    assert.notEqual(loadConfig(one).harnessToken, loadConfig(two).harnessToken);
    assert.throws(() => initConfig(one), /exist/);
    assert.equal(loadConfig(one).stateFile, join(dir, 'bridge-state.json'));
  } finally { rmSync(dir, { recursive: true, force: true }); }
});

test('file sharing is opt-in, relative to the config, and separate from private Bridge files', () => {
  const dir = mkdtempSync(join(tmpdir(), 'phone-config-test-'));
  try {
    const path = join(dir, 'config.json'); initConfig(path);
    const config = loadConfig(path);
    assert.equal(config.transferDir, undefined);
    const load = (options: object) => {
      writeFileSync(path, JSON.stringify({ ...config, ...options }));
      return loadConfig(path);
    };
    const enabled = load({ transferDir: 'shared', maxFileBytes: 234567 });
    assert.equal(enabled.transferDir, join(dir, 'shared'));
    assert.equal(enabled.maxFileBytes, 234567);
    for (const maxFileBytes of [0, -1, 1.5, '42']) assert.throws(() => load({ maxFileBytes }));
    for (const transferDir of ['', '  ', '.']) assert.throws(() => load({ transferDir }));
    assert.throws(() => load({ transferDir: 'shared', stateFile: 'shared/private/state.json' }));
    assert.throws(() => load({ transferDir: 'shared', tls: { certFile: 'server.crt', keyFile: 'shared/server.key' } }));
  } finally { rmSync(dir, { recursive: true, force: true }); }
});

test('default image size is optional and must fit the inline byte budget', () => {
  const dir = mkdtempSync(join(tmpdir(), 'phone-config-test-'));
  try {
    const path = join(dir, 'config.json'); initConfig(path);
    const config = loadConfig(path);
    assert.equal(config.defaultImageBytes, undefined);
    const load = (defaultImageBytes: unknown) => {
      writeFileSync(path, JSON.stringify({ ...config, defaultImageBytes }));
      return loadConfig(path).defaultImageBytes;
    };
    for (const size of [1, 483921, 8388608]) assert.equal(load(size), size);
    for (const size of [0, -1, 8388609, 1.5, '1024', null]) assert.throws(() => load(size));
  } finally { rmSync(dir, { recursive: true, force: true }); }
});

test('remote plaintext and unprotected public binding require explicit development opt-in', () => {
  const dir = mkdtempSync(join(tmpdir(), 'phone-config-test-'));
  try {
    const path = join(dir, 'config.json'); initConfig(path);
    const config = loadConfig(path);
    writeFileSync(path, JSON.stringify({ ...config, publicUrl: 'http://192.168.1.2:8787' }));
    assert.throws(() => loadConfig(path), /HTTPS/);
    writeFileSync(path, JSON.stringify({ ...config, host: '0.0.0.0', publicUrl: 'https://bridge.example.com' }));
    assert.throws(() => loadConfig(path), /loopback/);
    writeFileSync(path, JSON.stringify({ ...config, host: '0.0.0.0', publicUrl: 'http://192.168.1.2:8787', allowInsecureLan: true }));
    assert.equal(loadConfig(path).allowInsecureLan, true);
  } finally { rmSync(dir, { recursive: true, force: true }); }
});
