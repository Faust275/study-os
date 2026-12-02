import assert from 'node:assert/strict';
import { webcrypto } from 'node:crypto';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const core = require('../sync-core.js');

const code = core.makeCode(webcrypto);
assert.match(code, /^[0-9A-F]{32}$/, 'pairing code must be 32 uppercase hex chars');
assert.equal(core.normalizeCode(code.toLowerCase()), code, 'lowercase codes must normalize');
assert.equal(core.normalizeCode(core.formatCode(code)), code, 'formatted codes must normalize back');
assert.equal(core.normalizeCode('abc'), '', 'short codes must be rejected');
assert.equal(core.normalizeCode('0'.repeat(32)), '', 'all-zero codes must be rejected');

const a = await core.derive(code, webcrypto);
const a2 = await core.derive(core.formatCode(code), webcrypto);
assert.match(a.id, /^[0-9a-f]{64}$/, 'sync id must be sha-256 hex');
assert.equal(a.id, a2.id, 'same code must derive the same id');
const other = await core.derive(core.makeCode(webcrypto), webcrypto);
assert.notEqual(a.id, other.id, 'different codes must derive different ids');

const plain = JSON.stringify({ diary: [{ text: '今天复习 ch05 中值定理' }], _savedAt: 123456 });
const cipher = await core.encryptText(a.key, plain, webcrypto);
assert.notEqual(cipher, plain, 'cipher must not equal plaintext');
assert.equal(await core.decryptText(a.key, cipher, webcrypto), plain, 'decrypt must round-trip');
assert.notEqual(await core.encryptText(a.key, plain, webcrypto), cipher, 'random IV must change ciphertext');
await assert.rejects(core.decryptText(other.key, cipher, webcrypto), 'wrong key must fail');
const tampered = cipher.slice(0, -4) + (cipher.slice(-4) === 'AAAA' ? 'BBBB' : 'AAAA');
await assert.rejects(core.decryptText(a.key, tampered, webcrypto), 'tampered ciphertext must fail');

const meta = { lastSyncedSavedAt: 1000, lastSyncedSha: 'sha-a' };
assert.equal(core.classify(meta, 1000, 'sha-a'), 'none', 'unchanged must be a no-op');
assert.equal(core.classify(meta, 2000, 'sha-a'), 'push', 'local-only change must push');
assert.equal(core.classify(meta, 1000, 'sha-b'), 'pull', 'cloud-only change must pull');
assert.equal(core.classify(meta, 2000, 'sha-b'), 'conflict', 'both changed must conflict');
assert.equal(core.classify(meta, 1000, ''), 'push', 'empty cloud must push');
assert.equal(core.classify({}, 5, ''), 'push', 'fresh pairing with local data must push');
assert.equal(core.classify({}, 0, 'sha-x'), 'pull', 'fresh pairing with cloud data must pull');
assert.equal(core.classify({ lastSyncedSavedAt: 1000 }, 1000, 'sha-a'), 'pull',
  'legacy meta without sha must pull once to record it');
// 云端 sha 相同 + 本机 _savedAt 因时钟不同而偏差，也不再触发重复拉取
assert.equal(core.classify(meta, 999, 'sha-a'), 'none', 'clock skew alone must not trigger a sync');

console.log('[PASS] sync-core: pairing code / AES-GCM round-trip / tamper rejection / classify (push|pull|conflict|none, sha-based)');
