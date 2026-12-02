/* StudyOS 云同步协议内核：配对码派生 id/key，AES-GCM 加密整份 state。
   服务端只保存 id、rev、时间戳与密文；没有配对码无法解密。 */
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.StudyOSSyncCore = factory();
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';
  var CODE_LEN = 32;

  function bytesToHex(buf) {
    var b = new Uint8Array(buf);
    var out = '';
    for (var i = 0; i < b.length; i++) out += ('0' + b[i].toString(16)).slice(-2);
    return out;
  }

  function bytesToB64(buf) {
    var b = buf instanceof Uint8Array ? buf : new Uint8Array(buf);
    var s = '';
    for (var i = 0; i < b.length; i++) s += String.fromCharCode(b[i]);
    if (typeof btoa === 'function') return btoa(s);
    return Buffer.from(s, 'binary').toString('base64');
  }

  function b64ToBytes(str) {
    var s = typeof atob === 'function' ? atob(str) : Buffer.from(str, 'base64').toString('binary');
    var out = new Uint8Array(s.length);
    for (var i = 0; i < s.length; i++) out[i] = s.charCodeAt(i);
    return out;
  }

  function utf8ToB64(str) {
    return bytesToB64(new TextEncoder().encode(String(str)));
  }

  function b64ToUtf8(b64) {
    return new TextDecoder().decode(b64ToBytes(String(b64).replace(/\s+/g, '')));
  }

  function normalizeCode(input) {
    var s = String(input == null ? '' : input).toUpperCase().replace(/[^0-9A-F]/g, '');
    if (s.length !== CODE_LEN || /^0+$/.test(s)) return '';
    return s;
  }

  function formatCode(code) {
    var s = normalizeCode(code);
    return s ? s.replace(/(.{4})(?=.)/g, '$1-') : '';
  }

  function makeCode(cryptoObj) {
    var c = cryptoObj || (typeof crypto !== 'undefined' ? crypto : null);
    if (!c || !c.getRandomValues) return '';
    var buf = new Uint8Array(CODE_LEN / 2);
    c.getRandomValues(buf);
    return bytesToHex(buf).toUpperCase();
  }

  function pickCrypto(cryptoObj) {
    var c = cryptoObj || (typeof crypto !== 'undefined' ? crypto : null);
    if (!c || !c.subtle || !c.getRandomValues) throw new Error('NO_WEB_CRYPTO');
    return c;
  }

  function derive(code, cryptoObj) {
    var c = pickCrypto(cryptoObj);
    var normalized = normalizeCode(code);
    if (!normalized) return Promise.reject(new Error('BAD_CODE'));
    var enc = new TextEncoder();
    return Promise.all([
      c.subtle.digest('SHA-256', enc.encode('studyos-sync-id-v1|' + normalized)),
      c.subtle.digest('SHA-256', enc.encode('studyos-sync-key-v1|' + normalized))
    ]).then(function (pair) {
      return c.subtle.importKey('raw', pair[1], { name: 'AES-GCM' }, false, ['encrypt', 'decrypt'])
        .then(function (key) { return { id: bytesToHex(pair[0]), key: key }; });
    });
  }

  function encryptText(key, text, cryptoObj) {
    var c = pickCrypto(cryptoObj);
    var iv = new Uint8Array(12);
    c.getRandomValues(iv);
    return c.subtle.encrypt({ name: 'AES-GCM', iv: iv }, key, new TextEncoder().encode(String(text)))
      .then(function (ct) {
        var out = new Uint8Array(12 + ct.byteLength);
        out.set(iv);
        out.set(new Uint8Array(ct), 12);
        return bytesToB64(out);
      });
  }

  function decryptText(key, b64, cryptoObj) {
    var c = pickCrypto(cryptoObj);
    var bytes = b64ToBytes(b64);
    if (bytes.length < 13) return Promise.reject(new Error('BAD_CIPHER'));
    return c.subtle.decrypt({ name: 'AES-GCM', iv: bytes.slice(0, 12) }, key, bytes.slice(12))
      .then(function (pt) { return new TextDecoder().decode(pt); });
  }

  // 返回 push / pull / conflict / none。
  // 本机是否改动只和同一台设备记录的 lastSyncedSavedAt 比；云端是否改动只看
  // 文件 sha 是否变化，不比较两台设备的 _savedAt，避免时钟偏差造成反复拉取或漏同步。
  function classify(meta, localSavedAt, cloudSha) {
    var base = Number(meta && meta.lastSyncedSavedAt) || 0;
    var localChanged = (Number(localSavedAt) || 0) > base;
    if (!cloudSha) return 'push';
    var syncedSha = String((meta && meta.lastSyncedSha) || '');
    var cloudChanged = String(cloudSha) !== syncedSha;
    if (cloudChanged && localChanged) return 'conflict';
    if (cloudChanged) return 'pull';
    if (localChanged) return 'push';
    return 'none';
  }

  function ghError(code, message, status) {
    var err = new Error(message || code);
    err.code = code;
    if (status) err.status = status;
    return err;
  }

  /* GitHub 私有仓库存储：Contents API 读写 sync/<id>.json。
     单文件一读一写，空仓库可直接写入首个提交（Git Data API 在空仓会 409）；
     文件 sha 充当乐观锁，写冲突返回 CONFLICT。只依赖 fetch + 令牌，
     令牌只放在 Authorization 头，不进入 URL。record 形状：
     { v, rev, updatedAt, deviceId, cipher }。 */
  function createGitHubTransport(opts) {
    opts = opts || {};
    var fetchImpl = opts.fetchImpl || (typeof fetch === 'function' ? fetch : null);
    var owner = String(opts.owner || '').trim();
    var repo = String(opts.repo || '').trim();
    var token = String(opts.token || '').trim();
    var branch = String(opts.branch || 'main').trim() || 'main';
    var timeoutMs = Number(opts.timeoutMs) > 0 ? Number(opts.timeoutMs) : 20000;
    if (!fetchImpl) throw ghError('NO_FETCH', 'no fetch');
    if (!/^[A-Za-z0-9_.-]+$/.test(owner) || !/^[A-Za-z0-9_.-]+$/.test(repo) || !token) {
      throw ghError('BAD_CONFIG', 'bad github config');
    }
    var apiBase = 'https://api.github.com/repos/' + encodeURIComponent(owner) + '/' + encodeURIComponent(repo);

    function encodePath(p) {
      return String(p).split('/').map(encodeURIComponent).join('/');
    }

    function api(method, path, body) {
      var headers = {
        'Accept': 'application/vnd.github+json',
        'Authorization': 'Bearer ' + token,
        'X-GitHub-Api-Version': '2022-11-28'
      };
      var init = { method: method, headers: headers, cache: 'no-store' };
      if (body !== undefined) {
        headers['Content-Type'] = 'application/json';
        init.body = JSON.stringify(body);
      }
      var controller = null;
      var timer = null;
      if (typeof AbortController === 'function') {
        controller = new AbortController();
        init.signal = controller.signal;
        timer = setTimeout(function () { try { controller.abort(); } catch (e) {} }, timeoutMs);
      }
      function clear() { if (timer) { clearTimeout(timer); timer = null; } }
      var pending;
      try { pending = fetchImpl(apiBase + path, init); } catch (e) { clear(); return Promise.reject(e); }
      return Promise.resolve(pending).then(function (res) {
        return Promise.resolve(res.text()).then(function (text) {
          var data = null;
          if (text) { try { data = JSON.parse(text); } catch (e) {} }
          return { res: res, data: data };
        });
      }).then(function (r) {
        clear();
        var res = r.res;
        if (res.status === 401) throw ghError('AUTH', 'bad token', 401);
        if (res.status === 403) {
          var rl = res.headers && typeof res.headers.get === 'function' ? res.headers.get('x-ratelimit-remaining') : null;
          if (rl === '0') throw ghError('RATE_LIMIT', 'github rate limited', 403);
          throw ghError('AUTH', 'forbidden', 403);
        }
        if (res.status === 404) throw ghError('NOT_FOUND', 'not found', 404);
        if (!res.ok) throw ghError('HTTP', 'HTTP ' + res.status, res.status);
        return r.data || {};
      }, function (err) {
        clear();
        if (controller && controller.signal.aborted) throw ghError('TIMEOUT', 'request timed out');
        throw err;
      });
    }

    function conflict() { return ghError('CONFLICT', 'sync file changed'); }

    function read(path) {
      var url = '/contents/' + encodePath(path) + '?ref=' + encodeURIComponent(branch);
      return api('GET', url).then(function (data) {
        if (!data || !data.sha) throw ghError('BAD_RECORD', 'bad record');
        var content = typeof data.content === 'string' ? data.content : '';
        if (!content) throw ghError('TOO_LARGE', 'file too large for contents api');
        var rec;
        try { rec = JSON.parse(b64ToUtf8(content)); } catch (e) { throw ghError('BAD_RECORD', 'bad record'); }
        return { record: rec, sha: data.sha };
      }).catch(function (err) {
        if (err && err.code === 'NOT_FOUND') return null;
        throw err;
      });
    }

    // 空仓库首写也走这里：不带 sha 的 PUT 会创建首个提交与分支
    function write(path, record, baseSha) {
      var body = {
        message: 'sync: rev ' + (Number(record && record.rev) || 1),
        content: utf8ToB64(JSON.stringify(record)),
        branch: branch
      };
      if (baseSha) body.sha = baseSha;
      return api('PUT', '/contents/' + encodePath(path), body).then(function (data) {
        var sha = data && data.content && data.content.sha;
        if (!sha) throw ghError('HTTP', 'bad response');
        return sha;
      }).catch(function (err) {
        if (err && (err.status === 409 || err.status === 422)) throw conflict();
        throw err;
      });
    }

    return { read: read, write: write };
  }

  return {
    CODE_LEN: CODE_LEN,
    normalizeCode: normalizeCode,
    formatCode: formatCode,
    makeCode: makeCode,
    derive: derive,
    encryptText: encryptText,
    decryptText: decryptText,
    classify: classify,
    createGitHubTransport: createGitHubTransport,
    bytesToHex: bytesToHex
  };
});
