const MEDIA_TYPE = 'application/vnd.quick-deploy.encrypted.v1';
const RECORD_SIZE = 65536;
const RECORD_DATA = RECORD_SIZE - 17;
const MAX_BODY = 500 * 1024 * 1024;
const KEY_PATH = '/api/secure/key';
const EXCHANGE_PATH = '/api/secure/exchange';
const encode = new TextEncoder();
const decode = new TextDecoder('utf-8', { fatal: true });
const keys = new Map();

function random(length) {
  return crypto.getRandomValues(new Uint8Array(length));
}

function base64Url(bytes) {
  let text = '';
  for (let offset = 0; offset < bytes.length; offset += 8192) {
    text += String.fromCharCode(...bytes.subarray(offset, offset + 8192));
  }
  return btoa(text).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

let fallbackPromise = null;

function loadFallback() {
  if (!fallbackPromise) {
    fallbackPromise = import('./secure-crypto-fallback.js');
  }
  return fallbackPromise;
}

function fromBase64Url(text) {
  let base64 = text.replace(/-/g, '+').replace(/_/g, '/');
  while (base64.length % 4 !== 0) base64 += '=';
  return Uint8Array.from(atob(base64), ch => ch.charCodeAt(0));
}

function transportError(status, message) {
  const error = new Error(message || '控制台加密连接失败（HTTP ' + status + '）');
  error.status = status;
  return error;
}

function resolveRedirectedBase(fallbackBase, responseUrl) {
  if (!responseUrl) return fallbackBase;
  try {
    const url = new URL(responseUrl);
    if ((url.protocol === 'http:' || url.protocol === 'https:') && !url.search && !url.hash) {
      const href = url.href.replace(/\/+$/, '');
      if (href.endsWith(KEY_PATH)) {
        return href.slice(0, -KEY_PATH.length) || fallbackBase;
      }
    }
  } catch (_) {
    // Ignore malformed response URLs and fall back to configured base.
  }
  return fallbackBase;
}

function baseUrl(value) {
  const url = new URL(value);
  if ((url.protocol !== 'http:' && url.protocol !== 'https:') || url.username || url.password || url.search || url.hash) {
    throw new Error('请输入有效的 HTTP 或 HTTPS 控制台地址');
  }
  return url.href.replace(/\/+$/, '');
}

function publicKey(base) {
  const cached = keys.get(base);
  if (cached && Date.now() < cached.expires) return cached.key;
  const key = (async () => {
    const reply = await fetch(base + KEY_PATH, { cache: 'no-store', redirect: 'follow' });
    if (!reply.ok) {
      if (reply.redirected && reply.url) {
        throw transportError(reply.status, '加密公钥接口被重定向至 ' + reply.url + '（HTTP ' + reply.status + '），请检查服务地址或网关配置');
      }
      throw transportError(reply.status);
    }
    let material;
    try {
      material = await reply.json();
    } catch (_) {
      material = null;
    }
    if (!material?.keyId || !material?.publicKey) {
      if (reply.redirected && reply.url) {
        throw transportError(reply.status, '加密公钥接口被重定向至 ' + reply.url + '（HTTP ' + reply.status + '），请检查服务地址或网关配置');
      }
      throw new Error('无效的加密公钥响应');
    }
    const canonicalBase = resolveRedirectedBase(base, reply.url);
    const spki = fromBase64Url(material.publicKey);
    if (globalThis.crypto?.subtle) {
      const rsa = await crypto.subtle.importKey('spki', spki,
        { name: 'RSA-OAEP', hash: 'SHA-256' }, false, ['encrypt']);
      return { kid: material.keyId, subtle: true, rsa, base: canonicalBase };
    }
    const fb = await loadFallback();
    return { kid: material.keyId, subtle: false, rsa: fb.importRsaSpki(spki), base: canonicalBase };
  })();
  keys.set(base, { expires: Date.now() + 300000, key });
  key.catch(() => {
    if (keys.get(base)?.key === key) keys.delete(base);
  });
  return key;
}

async function requestMetadata(key, envelope) {
  const header = base64Url(encode.encode(JSON.stringify({
    alg: 'RSA-OAEP-256', enc: 'A256GCM', typ: 'quick-deploy-request-v1', kid: key.kid
  })));
  const cek = random(32);
  const iv = random(12);
  const aad = encode.encode(header);
  const plaintext = encode.encode(JSON.stringify(envelope));
  let wrapped;
  let sealed;
  if (key.subtle) {
    const aes = await crypto.subtle.importKey('raw', cek, 'AES-GCM', false, ['encrypt']);
    wrapped = new Uint8Array(await crypto.subtle.encrypt('RSA-OAEP', key.rsa, cek));
    sealed = new Uint8Array(await crypto.subtle.encrypt({
      name: 'AES-GCM', iv, additionalData: aad
    }, aes, plaintext));
  } else {
    const fb = await loadFallback();
    wrapped = fb.rsaOaepSha256Encrypt(key.rsa, cek, random);
    sealed = fb.aesGcmEncrypt(cek, iv, plaintext, aad);
  }
  const compact = encode.encode([header, base64Url(wrapped), base64Url(iv),
    base64Url(sealed.subarray(0, sealed.length - 16)), base64Url(sealed.subarray(sealed.length - 16))].join('.'));
  const length = new Uint8Array(4);
  new DataView(length.buffer).setUint32(0, compact.length);
  return new Blob([length, compact]);
}

async function recordKeys(inputKey, salt, usage) {
  if (globalThis.crypto?.subtle) {
    const key = await crypto.subtle.importKey('raw', inputKey, 'HKDF', false, ['deriveKey', 'deriveBits']);
    function parameters(label) {
      return { name: 'HKDF', hash: 'SHA-256', salt, info: encode.encode(label + '\u0000') };
    }
    const aes = await crypto.subtle.deriveKey(parameters('Content-Encoding: aes128gcm'), key,
      { name: 'AES-GCM', length: 128 }, false, [usage]);
    const iv = new Uint8Array(await crypto.subtle.deriveBits(parameters('Content-Encoding: nonce'), key, 96));
    return { subtle: true, aes, iv };
  }
  const fb = await loadFallback();
  const keyBytes = fb.hkdfSha256Derive(inputKey, salt, encode.encode('Content-Encoding: aes128gcm\u0000'), 16);
  const iv = fb.hkdfSha256Derive(inputKey, salt, encode.encode('Content-Encoding: nonce\u0000'), 12);
  return { subtle: false, keyBytes, iv };
}

function nonce(iv, index) {
  const value = iv.slice();
  for (let i = value.length - 1; index !== 0; i--, index >>>= 8) value[i] ^= index & 0xff;
  return value;
}

async function encryptBody(body, key, onProgress) {
  if (body.size > MAX_BODY) throw new Error('请求体超过 500 MB');
  const header = new Uint8Array(21);
  header.set(random(16));
  new DataView(header.buffer).setUint32(16, RECORD_SIZE);
  const keys = await recordKeys(key, header.subarray(0, 16), 'encrypt');
  const fb = keys.subtle ? null : await loadFallback();
  const records = [header];
  let offset = 0;
  let index = 0;
  do {
    const end = Math.min(offset + RECORD_DATA, body.size);
    const data = new Uint8Array(end - offset + 1);
    data.set(new Uint8Array(await body.slice(offset, end).arrayBuffer()));
    data[data.length - 1] = end === body.size ? 2 : 1;
    const recordIv = nonce(keys.iv, index++);
    const cipherBytes = keys.subtle
      ? new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv: recordIv }, keys.aes, data))
      : fb.aesGcmEncrypt(keys.keyBytes, recordIv, data);
    records.push(new Blob([cipherBytes]));
    offset = end;
    if (onProgress && body.size) {
      onProgress({ percent: Math.round(offset / body.size * 100), loaded: offset, total: body.size, phase: 'encrypting' });
    }
  } while (offset < body.size);
  return new Blob(records);
}

async function decryptResponse(body, key) {
  if (body.size < 38 || body.size > MAX_BODY + 1048576) throw new Error('无效的加密响应大小');
  const header = new Uint8Array(await body.slice(0, 21).arrayBuffer());
  const size = new DataView(header.buffer).getUint32(16);
  if (header[20] !== 0 || size < 18 || size > RECORD_SIZE) throw new Error('无效的加密响应头');
  const keys = await recordKeys(key, header.subarray(0, 16), 'decrypt');
  const fb = keys.subtle ? null : await loadFallback();
  const plaintext = [];
  for (let offset = 21, index = 0; offset < body.size; offset += size, index++) {
    const end = Math.min(offset + size, body.size);
    const encoded = new Uint8Array(await body.slice(offset, end).arrayBuffer());
    const recordIv = nonce(keys.iv, index);
    const data = keys.subtle
      ? new Uint8Array(await crypto.subtle.decrypt({ name: 'AES-GCM', iv: recordIv }, keys.aes, encoded))
      : fb.aesGcmDecrypt(keys.keyBytes, recordIv, encoded);
    let delimiter = data.length - 1;
    while (delimiter >= 0 && data[delimiter] === 0) delimiter--;
    if (delimiter < 0 || data[delimiter] !== (end === body.size ? 2 : 1)) throw new Error('加密响应不完整');
    plaintext.push(new Blob([data.subarray(0, delimiter)]));
  }
  const blob = new Blob(plaintext);
  if (blob.size < 4 || blob.size > MAX_BODY + 32772) throw new Error('无效的解密报文大小');
  const length = new DataView(await blob.slice(0, 4).arrayBuffer()).getUint32(0);
  if (length === 0 || length > 32768 || length + 4 > blob.size) throw new Error('无效的响应元数据');
  const metadata = JSON.parse(decode.decode(await blob.slice(4, length + 4).arrayBuffer()));
  if (!Number.isInteger(metadata.status) || metadata.status < 200 || metadata.status > 599) {
    throw new Error('无效的响应状态');
  }
  return { ...metadata, body: blob.slice(length + 4, blob.size, metadata.contentType || '') };
}

async function send(url, body, onProgress) {
  if (!onProgress) {
    const reply = await fetch(url, {
      method: 'POST', headers: { 'Content-Type': MEDIA_TYPE }, body, redirect: 'follow', cache: 'no-store'
    });
    return {
      status: reply.status,
      header: name => reply.headers.get(name),
      body: await reply.blob(),
      redirected: reply.redirected,
      responseUrl: reply.url || url
    };
  }
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('POST', url);
    xhr.responseType = 'blob';
    xhr.setRequestHeader('Content-Type', MEDIA_TYPE);
    xhr.upload.addEventListener('progress', event => onProgress({
      percent: event.lengthComputable ? Math.round(event.loaded / event.total * 100) : null,
      loaded: event.loaded, total: event.total, phase: 'uploading'
    }));
    xhr.upload.addEventListener('load', () => onProgress({
      percent: 100, loaded: body.size, total: body.size, phase: 'processing'
    }));
    xhr.addEventListener('load', () => {
      resolve({
        status: xhr.status,
        header: name => xhr.getResponseHeader(name),
        body: xhr.response,
        redirected: Boolean(xhr.responseURL && xhr.responseURL !== url),
        responseUrl: xhr.responseURL || url
      });
    });
    xhr.addEventListener('error', () => reject(new Error('加密上传失败，请检查网络连接')));
    xhr.send(body);
  });
}

export async function exchange(options) {
  const base = baseUrl(options.baseUrl);
  const requestKey = random(16);
  const responseKey = random(16);
  const id = base64Url(random(16));
  const payload = options.file || new Blob(options.jsonBody == null ? [] : [options.jsonBody]);
  const encrypted = await encryptBody(payload, requestKey, options.onProgress);
  for (let attempt = 0; attempt < 2; attempt++) {
    const key = await publicKey(base);
    const metadata = await requestMetadata(key, {
      id, issuedAt: Math.floor(Date.now() / 1000), method: options.method, target: options.target,
      apiToken: options.apiToken || null, adminToken: options.adminToken || null,
      contentType: options.file ? 'application/octet-stream' : options.jsonBody == null ? null : 'application/json',
      fileName: options.file ? options.file.name : null,
      requestKey: base64Url(requestKey), responseKey: base64Url(responseKey)
    });
    const exchangeUrl = (key.base || base) + EXCHANGE_PATH;
    const reply = await send(exchangeUrl, new Blob([metadata, encrypted], { type: MEDIA_TYPE }), options.onProgress);
    if (attempt === 0 && reply.status === 409 && reply.header('X-Quick-Deploy-Key-Refresh') === 'required') {
      keys.delete(base);
      continue;
    }
    const contentType = (reply.header('Content-Type') || '').split(';', 1)[0].trim().toLowerCase();
    if (reply.status !== 200 || contentType !== MEDIA_TYPE) {
      if (reply.redirected && reply.responseUrl && reply.responseUrl !== exchangeUrl) {
        throw transportError(reply.status, '加密接口被重定向至 ' + reply.responseUrl + '（HTTP ' + reply.status + '），请检查服务地址或网关配置');
      }
      throw transportError(reply.status);
    }
    return decryptResponse(reply.body, responseKey);
  }
}
