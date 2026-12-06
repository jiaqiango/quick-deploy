(function (global) {
  'use strict';

  const transportUrl = new URL('secure-transport.js', document.currentScript.src).href;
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

  function getBaseUrl(custom = getCustomBaseUrl()) {
    return normalizeBaseUrl(custom) || resolveDefaultBaseUrl();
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

  function buildTarget(path, query) {
    const cleanPath = path.startsWith('/') ? path : '/' + path;
    let url = cleanPath;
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

  async function request(method, path, options) {
    const opts = options || {};
    const connection = opts.connection;
    let response;
    try {
      const transport = await import(transportUrl);
      response = await transport.exchange({
        baseUrl: connection?.baseUrl ?? getBaseUrl(),
        method,
        target: buildTarget(path, opts.query),
        apiToken: connection?.apiToken ?? getToken(),
        adminToken: opts.headers?.['X-Plugin-Admin-Token'],
        jsonBody: opts.body === undefined ? null : JSON.stringify(opts.body),
        file: opts.file,
        onProgress: opts.onProgress
      });
    } catch (error) {
      throw new ApiError(error.status || 0, error.status || 0, error.message, null);
    }

    const text = await response.body.text();
    let json = null;
    if (text) {
      try {
        json = JSON.parse(text);
      } catch (_) {
        // Some handlers return a textual response.
      }
    }
    if (response.status === 401 || json?.code === 401) {
      if (connection) {
        throw new ApiError(401, 401, '访问令牌校验失败，请核对服务地址和该宿主的 quick-deploy.api-token。', json);
      }
      notifyUnauthorized();
    }
    if (response.status < 200 || response.status >= 300 || (json && typeof json.code === 'number' && json.code !== 200)) {
      const code = json && typeof json.code === 'number' ? json.code : response.status;
      throw new ApiError(response.status, code, json?.message || 'HTTP ' + response.status, json);
    }
    return json && typeof json.code === 'number' ? json.data : json;
  }

  function requestJson(method, path, options) {
    return request(method, path, options);
  }

  function uploadMultipart(path, file, query, onProgress, headers) {
    return request('POST', path, { file, query, onProgress, headers });
  }

  function listPlugins(options) {
    return requestJson('GET', '/api/console/plugins', options);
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

    requestJson,
    uploadMultipart,
    listPlugins,
    testConnection: (baseUrl, apiToken) => listPlugins({
      connection: { baseUrl: getBaseUrl(baseUrl), apiToken: apiToken.trim() }
    }),
    uploadPlugin: (id, file, adminToken, onProgress) =>
      uploadMultipart('/api/console/plugins/' + encodeURIComponent(id) + '/versions', file, null, onProgress, {
        'X-Plugin-Admin-Token': adminToken
      }),
    activatePlugin: (id, version, adminToken) =>
      requestJson('POST', '/api/console/plugins/' + encodeURIComponent(id) + '/activate', {
        body: { version },
        headers: { 'X-Plugin-Admin-Token': adminToken }
      })
  };

  global.QD = global.QD || {};
  global.QD.api = api;
})(window);
