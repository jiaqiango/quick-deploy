(function (global) {
  'use strict';

  const STORAGE_KEYS = {
    BASE_URL: 'qd_base_url',
    API_TOKEN: 'qd_api_token',
    THEME: 'qd_theme',
    LOG_LINES: 'qd_log_lines',
    POLL_SEC: 'qd_poll_sec'
  };

  function resolveDefaultBaseUrl() {
    if (global.location.protocol === 'file:') {
      return 'http://127.0.0.1:9090';
    }
    const baseEl = global.document && global.document.querySelector ? global.document.querySelector('base[href]') : null;
    if (baseEl && baseEl.href) {
      return normalizeBaseUrl(baseEl.href);
    }
    const path = global.location.pathname || '/';
    const dir = path.replace(/\/[^/]*\.html?$/i, '').replace(/\/+$/, '');
    return global.location.origin + dir;
  }

  function normalizeBaseUrl(url) {
    return String(url || '').trim().replace(/\/+$/, '');
  }

  function getCustomBaseUrl() {
    return normalizeBaseUrl(localStorage.getItem(STORAGE_KEYS.BASE_URL) || '');
  }

  function getBaseUrl() {
    const custom = getCustomBaseUrl();
    return custom || resolveDefaultBaseUrl();
  }

  function setCustomBaseUrl(url) {
    const clean = normalizeBaseUrl(url);
    if (clean) {
      localStorage.setItem(STORAGE_KEYS.BASE_URL, clean);
    } else {
      localStorage.removeItem(STORAGE_KEYS.BASE_URL);
    }
  }

  function getToken() {
    return (localStorage.getItem(STORAGE_KEYS.API_TOKEN) || '').trim();
  }

  function setToken(token) {
    const val = (token || '').trim();
    if (val) {
      localStorage.setItem(STORAGE_KEYS.API_TOKEN, val);
    } else {
      localStorage.removeItem(STORAGE_KEYS.API_TOKEN);
    }
  }

  function getPrefs() {
    const rawLines = parseInt(localStorage.getItem(STORAGE_KEYS.LOG_LINES) || '200', 10);
    const rawPoll = parseInt(localStorage.getItem(STORAGE_KEYS.POLL_SEC) || '5', 10);
    return {
      theme: localStorage.getItem(STORAGE_KEYS.THEME) || 'light',
      logLines: Number.isFinite(rawLines) && rawLines >= 10 ? Math.min(rawLines, 5000) : 200,
      pollSec: Number.isFinite(rawPoll) && rawPoll >= 2 ? Math.min(rawPoll, 120) : 5
    };
  }

  function setPrefs(patch) {
    if (patch.theme) localStorage.setItem(STORAGE_KEYS.THEME, patch.theme);
    if (patch.logLines !== undefined) localStorage.setItem(STORAGE_KEYS.LOG_LINES, String(patch.logLines));
    if (patch.pollSec !== undefined) localStorage.setItem(STORAGE_KEYS.POLL_SEC, String(patch.pollSec));
  }

  class ApiError extends Error {
    constructor(status, code, message, payload) {
      super(message || 'Request failed');
      this.name = 'ApiError';
      this.status = status;
      this.code = code;
      this.payload = payload || null;
    }
  }

  function buildUrl(path, query) {
    const base = getBaseUrl();
    const cleanPath = path.startsWith('/') ? path : '/' + path;
    let url = base + cleanPath;
    if (query && typeof query === 'object') {
      const params = new URLSearchParams();
      Object.entries(query).forEach(([k, v]) => {
        if (v !== undefined && v !== null && String(v).trim() !== '') {
          params.set(k, String(v).trim());
        }
      });
      const qs = params.toString();
      if (qs) {
        url += (url.includes('?') ? '&' : '?') + qs;
      }
    }
    return url;
  }

  function notifyUnauthorized() {
    try {
      global.dispatchEvent(new CustomEvent('qd:unauthorized'));
    } catch (_) {
      // ignore
    }
  }

  // SQL must not travel as plain text in the HTTP payload: UTF-8 bytes -> Base64.
  function encodeBase64Utf8(text) {
    const bytes = new TextEncoder().encode(String(text === undefined || text === null ? '' : text));
    let binary = '';
    const chunk = 0x8000;
    for (let i = 0; i < bytes.length; i += chunk) {
      binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
    }
    return btoa(binary);
  }

  async function requestJson(method, path, options) {
    const opts = options || {};
    const url = buildUrl(path, opts.query);
    const headers = Object.assign({}, opts.headers || {});
    const token = getToken();
    if (token) {
      headers['X-Deploy-Token'] = token;
    }

    const fetchOpts = {
      method: method,
      headers: headers
    };
    if (opts.body !== undefined) {
      headers['Content-Type'] = 'application/json';
      fetchOpts.body = JSON.stringify(opts.body);
    }

    let response;
    try {
      response = await fetch(url, fetchOpts);
    } catch (networkErr) {
      throw new ApiError(0, 0, '网络请求失败，无法连接到服务 (' + url + '): ' + (networkErr.message || networkErr), null);
    }

    const rawText = await response.text();
    let json = null;
    if (rawText) {
      try {
        json = JSON.parse(rawText);
      } catch (_) {
        json = null;
      }
    }

    if (response.status === 401) {
      notifyUnauthorized();
    }

    if (!response.ok) {
      const msg = (json && json.message) ? json.message : ('HTTP ' + response.status + (rawText ? ': ' + rawText.slice(0, 200) : ''));
      const code = (json && json.code) ? json.code : response.status;
      throw new ApiError(response.status, code, msg, json);
    }

    if (json && typeof json.code === 'number') {
      if (json.code !== 200) {
        if (json.code === 401) notifyUnauthorized();
        throw new ApiError(response.status, json.code, json.message || 'API error', json);
      }
      return json.data;
    }

    return json;
  }

  function uploadMultipart(path, file, query, onProgress) {
    return new Promise((resolve, reject) => {
      const url = buildUrl(path, query);
      const xhr = new XMLHttpRequest();
      xhr.open('POST', url, true);

      const token = getToken();
      if (token) {
        xhr.setRequestHeader('X-Deploy-Token', token);
      }

      if (xhr.upload && typeof onProgress === 'function') {
        xhr.upload.addEventListener('progress', (evt) => {
          if (evt.lengthComputable) {
            const pct = Math.min(100, Math.round((evt.loaded / evt.total) * 100));
            onProgress({ percent: pct, loaded: evt.loaded, total: evt.total, phase: pct < 100 ? 'uploading' : 'processing' });
          } else {
            onProgress({ percent: null, loaded: evt.loaded, total: 0, phase: 'uploading' });
          }
        });
        xhr.upload.addEventListener('load', () => {
          onProgress({ percent: 100, loaded: file.size, total: file.size, phase: 'processing' });
        });
      }

      xhr.onreadystatechange = function () {
        if (xhr.readyState !== 4) return;
        const rawText = xhr.responseText || '';
        let json = null;
        if (rawText) {
          try {
            json = JSON.parse(rawText);
          } catch (_) {
            json = null;
          }
        }
        if (xhr.status === 401) {
          notifyUnauthorized();
        }
        if (xhr.status === 0) {
          reject(new ApiError(0, 0, '网络中断或无法连接到服务 (' + url + ')', null));
          return;
        }
        if (xhr.status < 200 || xhr.status >= 300) {
          const msg = (json && json.message) ? json.message : ('HTTP ' + xhr.status + (rawText ? ': ' + rawText.slice(0, 200) : ''));
          const code = (json && json.code) ? json.code : xhr.status;
          reject(new ApiError(xhr.status, code, msg, json));
          return;
        }
        if (json && typeof json.code === 'number') {
          if (json.code !== 200) {
            if (json.code === 401) notifyUnauthorized();
            reject(new ApiError(xhr.status, json.code, json.message || 'Upload failed', json));
            return;
          }
          resolve(json.data);
          return;
        }
        resolve(json);
      };

      const form = new FormData();
      form.append('file', file);
      xhr.send(form);
    });
  }

  const api = {
    STORAGE_KEYS,
    ApiError,
    resolveDefaultBaseUrl,
    getCustomBaseUrl,
    getBaseUrl,
    setCustomBaseUrl,
    getToken,
    setToken,
    getPrefs,
    setPrefs,

    // Projects
    listProjects: () => requestJson('GET', '/api/projects'),
    getProject: (id) => requestJson('GET', '/api/projects/' + encodeURIComponent(id)),
    saveProject: (projectReq) => requestJson('POST', '/api/projects', { body: projectReq }),

    // Source Upload & Pipeline
    uploadSource: (id, file, version, onProgress) =>
      uploadMultipart('/api/projects/' + encodeURIComponent(id) + '/upload', file, version ? { version } : null, onProgress),
    runPipeline: (id, file, version, onProgress) =>
      uploadMultipart('/api/projects/' + encodeURIComponent(id) + '/pipeline', file, version ? { version } : null, onProgress),

    // Builds
    triggerBuild: (id, buildReq) =>
      requestJson('POST', '/api/projects/' + encodeURIComponent(id) + '/build', { body: buildReq || {} }),
    listBuilds: (id) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/builds'),
    getBuild: (id, buildId) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/builds/' + encodeURIComponent(buildId)),
    getBuildLog: (id, buildId, lines) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/builds/' + encodeURIComponent(buildId) + '/log', {
        query: { lines: lines || getPrefs().logLines }
      }),

    // Deploy & Runtime Ops
    deploy: (id, deployReq) =>
      requestJson('POST', '/api/projects/' + encodeURIComponent(id) + '/deploy', { body: deployReq || {} }),
    stop: (id, serverId) =>
      requestJson('POST', '/api/projects/' + encodeURIComponent(id) + '/stop', { query: serverId ? { serverId } : null }),
    restart: (id, serverId) =>
      requestJson('POST', '/api/projects/' + encodeURIComponent(id) + '/restart', { query: serverId ? { serverId } : null }),
    getStatus: (id) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/status'),
    installPlugin: (id, serverId) =>
      requestJson('POST', '/api/projects/' + encodeURIComponent(id) + '/plugin/install', {
        query: serverId ? { serverId } : null
      }),
    getPluginStatus: (id) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/plugin/status'),
    listDeployments: (id) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/deployments'),
    getDeployment: (id, deploymentId) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/deployments/' + encodeURIComponent(deploymentId)),
    tailRuntimeLogs: (id, serverId, lines) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/logs', {
        query: { serverId: serverId || undefined, lines: lines || getPrefs().logLines }
      }),

    // Database connections and read-only queries
    listDatabases: () => requestJson('GET', '/api/databases'),
    saveDatabase: (config) => requestJson('POST', '/api/databases', { body: config }),
    deleteDatabase: (id) => requestJson('DELETE', '/api/databases/' + encodeURIComponent(id)),
    testDatabase: (config) => requestJson('POST', '/api/databases/test', { body: config }),
    listDatabaseTables: (id) => requestJson('GET', '/api/databases/' + encodeURIComponent(id) + '/tables'),
    queryDatabase: (id, query) => requestJson('POST', '/api/databases/' + encodeURIComponent(id) + '/query', {
      body: { sqlBase64: encodeBase64Utf8(query && query.sql), maxRows: query ? query.maxRows : undefined }
    }),

    // Git Mirrors
    listMirrors: () => requestJson('GET', '/api/git-mirrors'),
    getMirror: (id) => requestJson('GET', '/api/git-mirrors/' + encodeURIComponent(id)),
    saveMirror: (mirrorReq) => requestJson('POST', '/api/git-mirrors', { body: mirrorReq }),
    importMirrorPacket: (id, file, onProgress) =>
      uploadMultipart('/api/git-mirrors/' + encodeURIComponent(id) + '/import', file, null, onProgress),
    scanMirrorInbox: (id) =>
      requestJson('POST', '/api/git-mirrors/' + encodeURIComponent(id) + '/scan-inbox'),
    rebuildMirror: (id) =>
      requestJson('POST', '/api/git-mirrors/' + encodeURIComponent(id) + '/rebuild'),
    listMirrorRecords: (id) =>
      requestJson('GET', '/api/git-mirrors/' + encodeURIComponent(id) + '/records'),
    tailMirrorLogs: (id, lines) =>
      requestJson('GET', '/api/git-mirrors/' + encodeURIComponent(id) + '/logs', {
        query: { lines: lines || getPrefs().logLines }
      })
  };

  global.QD = global.QD || {};
  global.QD.api = api;
})(window);
