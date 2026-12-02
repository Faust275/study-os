import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const core = require('../sync-core.js');

const TOKEN = 'github_pat_test_token_1234567890';
const OWNER = 'faust275';
const REPO = 'studyos-sync-data';
const PATH = 'sync/' + 'a'.repeat(64) + '.json';

function b64utf8(s) { return Buffer.from(s, 'utf8').toString('base64'); }

// 最小 Contents API 假服务：空仓库 GET 404、PUT 无 sha 可在空仓建首提交，
// 带 stale sha 或文件已存在却缺 sha 时返回 409/422，模拟真实并发语义。
function createFakeGitHub() {
  const state = {
    files: new Map(), // path -> { sha, text }
    seq: 0,
    urls: [],
    beforePut: null
  };
  function next(prefix) { state.seq++; return prefix + '-' + state.seq.toString(16).padStart(8, '0'); }

  const fetchImpl = async (url, init = {}) => {
    state.urls.push(url);
    const headers = init.headers || {};
    const auth = headers.Authorization || headers.authorization;
    const respond = (status, body, extraHeaders) => ({
      status,
      ok: status >= 200 && status < 300,
      headers: extraHeaders ? { get: (k) => extraHeaders[String(k).toLowerCase()] ?? null } : undefined,
      text: async () => (body === undefined ? '' : JSON.stringify(body))
    });
    if (auth !== 'Bearer ' + TOKEN) return respond(401, { message: 'Bad credentials' });
    const base = 'https://api.github.com/repos/' + OWNER + '/' + REPO;
    if (!url.startsWith(base)) return respond(404, { message: 'Not Found' });
    let p = url.slice(base.length);
    const q = p.indexOf('?');
    if (q >= 0) p = p.slice(0, q);
    p = p.split('/').map((s) => decodeURIComponent(s)).join('/');
    const method = String(init.method || 'GET').toUpperCase();
    const body = init.body ? JSON.parse(init.body) : null;

    if (method === 'GET' && p.startsWith('/contents/')) {
      const path = p.slice('/contents/'.length);
      const file = state.files.get(path);
      if (!file) return respond(404, { message: 'Not Found' });
      return respond(200, { name: path.split('/').pop(), path, sha: file.sha, size: file.text.length, encoding: 'base64', content: b64utf8(file.text) });
    }
    if (method === 'PUT' && p.startsWith('/contents/')) {
      if (state.beforePut) { const fn = state.beforePut; state.beforePut = null; fn(state); }
      const path = p.slice('/contents/'.length);
      const file = state.files.get(path);
      if (body.sha) {
        if (!file) return respond(422, { message: 'sha supplied but file missing' });
        if (body.sha !== file.sha) return respond(409, { message: 'sha does not match' });
      } else if (file) {
        return respond(422, { message: "sha wasn't supplied" });
      }
      const sha = next('file');
      state.files.set(path, { sha, text: Buffer.from(body.content, 'base64').toString('utf8') });
      return respond(201, { content: { sha, path }, commit: { sha: next('commit') } });
    }
    return respond(404, { message: 'Not Found' });
  };

  state.concurrentWrite = function (path, record) {
    state.files.set(path, { sha: next('file'), text: JSON.stringify(record) });
  };

  return { state, fetchImpl };
}

const fake = createFakeGitHub();
const gh = core.createGitHubTransport({
  owner: OWNER, repo: REPO, token: TOKEN, branch: 'main', fetchImpl: fake.fetchImpl
});

// 1. 空仓库（无任何提交）读取为 null，首次写入直接建首提交，不再 409
assert.equal(await gh.read(PATH), null, 'empty repo must read as null');
const rec1 = { v: 1, rev: 1, updatedAt: 1000, deviceId: 'dev1', cipher: '第一份密文 · العربية' };
const sha1 = await gh.write(PATH, rec1, null);
assert.match(sha1, /^file-/, 'write must return file sha');
const read1 = await gh.read(PATH);
assert.deepEqual(read1.record, rec1, 'UTF-8 record must round-trip through contents api');
assert.equal(read1.sha, sha1, 'read sha must match written file');
console.log('[PASS] gh: empty repo -> first commit via contents api; UTF-8 round-trip');

// 2. 基于最新 sha 更新成功；旧 sha 再写必须 CONFLICT
const rec2 = { v: 1, rev: 2, updatedAt: 2000, deviceId: 'dev1', cipher: 'second' };
const sha2 = await gh.write(PATH, rec2, sha1);
const read2 = await gh.read(PATH);
assert.equal(read2.record.rev, 2, 'second write must be visible');
assert.notEqual(sha2, sha1, 'file sha must change');
await assert.rejects(gh.write(PATH, { rev: 3 }, sha1), (e) => e.code === 'CONFLICT', 'stale sha must conflict');
await assert.rejects(gh.write(PATH, { rev: 3 }, null), (e) => e.code === 'CONFLICT', 'missing sha on existing file must conflict');
console.log('[PASS] gh: sha update + stale/missing sha conflict');

// 3. 读与写之间被别人提交：PUT 409 -> CONFLICT（无覆盖）
fake.state.beforePut = function (state) { state.concurrentWrite(PATH, { v: 1, rev: 99, cipher: 'other device' }); };
await assert.rejects(gh.write(PATH, { rev: 3, cipher: 'mine' }, read2.sha), (e) => e.code === 'CONFLICT',
  'concurrent update must fail the sha check');
const afterRace = await gh.read(PATH);
assert.equal(afterRace.record.rev, 99, 'concurrent writer must win; mine must not overwrite');
console.log('[PASS] gh: concurrent update detected via sha, no silent overwrite');

// 4. 无权限 / 错误令牌 -> AUTH
const bad = core.createGitHubTransport({ owner: OWNER, repo: REPO, token: 'github_pat_wrong_token_000000', fetchImpl: fake.fetchImpl });
await assert.rejects(bad.read(PATH), (e) => e.code === 'AUTH', 'bad token must surface AUTH');
console.log('[PASS] gh: bad token rejected as AUTH');

// 5. 403 区分：限流 -> RATE_LIMIT，普通拒绝 -> AUTH
const rateLimited = core.createGitHubTransport({
  owner: OWNER, repo: REPO, token: TOKEN,
  fetchImpl: async () => ({
    status: 403, ok: false,
    headers: { get: (k) => (String(k).toLowerCase() === 'x-ratelimit-remaining' ? '0' : null) },
    text: async () => JSON.stringify({ message: 'API rate limit exceeded' })
  })
});
await assert.rejects(rateLimited.read(PATH), (e) => e.code === 'RATE_LIMIT', 'rate limit 403 must surface RATE_LIMIT');
const forbidden = core.createGitHubTransport({
  owner: OWNER, repo: REPO, token: TOKEN,
  fetchImpl: async () => ({ status: 403, ok: false, headers: { get: () => '37' }, text: async () => '{}' })
});
await assert.rejects(forbidden.read(PATH), (e) => e.code === 'AUTH', 'plain 403 must surface AUTH');
console.log('[PASS] gh: 403 split into RATE_LIMIT vs AUTH');

// 6. 令牌绝不出现在 URL；配置非法直接拒绝
assert(fake.state.urls.length > 0);
assert(!fake.state.urls.some((u) => u.includes(TOKEN)), 'token must never appear in request URLs');
assert.throws(() => core.createGitHubTransport({ owner: '', repo: REPO, token: TOKEN, fetchImpl: fake.fetchImpl }),
  (e) => e.code === 'BAD_CONFIG', 'missing owner must reject');
console.log('[PASS] gh: token kept out of URLs; invalid config rejected');
