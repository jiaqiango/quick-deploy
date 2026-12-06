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

function fromBase64Url(text) {
  return Uint8Array.from(atob(text.replace(/-/g, '+').replace(/_/g, '/')), ch => ch.charCodeAt(0));
}

function transportError(status) {
  const error = new Error('控制台加密连接失败（HTTP ' + status + '）');
  error.status = status;
  return error;
}

function baseUrl(value) {
  const url = new URL(value);
  if (url.protocol !== 'https:' || url.username || url.password || url.search || url.hash || !globalThis.crypto?.subtle) {
    throw new Error('请通过可信的 HTTPS 地址访问 Quick-Deploy 控制台');
  }
  return url.href.replace(/\/+$/, '');
}

function publicKey(base) {
  const cached = keys.get(base);
  if (cached && Date.now() < cached.expires) return cached.key;
  const key = (async () => {
    const reply = await fetch(base + KEY_PATH, { cache: 'no-store', redirect: 'error' });
    if (!reply.ok) throw transportError(reply.status);
    const material = await reply.json();
    const rsa = await crypto.subtle.importKey('spki', fromBase64Url(material.publicKey),
      { name: 'RSA-OAEP', hash: 'SHA-256' }, false, ['encrypt']);
    return { kid: material.keyId, rsa };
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
  const aes = await crypto.subtle.importKey('raw', cek, 'AES-GCM', false, ['encrypt']);
  const wrapped = await crypto.subtle.encrypt('RSA-OAEP', key.rsa, cek);
  const sealed = new Uint8Array(await crypto.subtle.encrypt({
    name: 'AES-GCM', iv, additionalData: encode.encode(header)
  }, aes, encode.encode(JSON.stringify(envelope))));
  const compact = encode.encode([header, base64Url(new Uint8Array(wrapped)), base64Url(iv),
    base64Url(sealed.subarray(0, sealed.length - 16)), base64Url(sealed.subarray(sealed.length - 16))].join('.'));
  const length = new Uint8Array(4);
  new DataView(length.buffer).setUint32(0, compact.length);
  return new Blob([length, compact]);
}

async function recordKeys(inputKey, salt, usage) {
  const key = await crypto.subtle.importKey('raw', inputKey, 'HKDF', false, ['deriveKey', 'deriveBits']);
  function parameters(label) {
    return { name: 'HKDF', hash: 'SHA-256', salt, info: encode.encode(label + '\u0000') };
  }
  const aes = await crypto.subtle.deriveKey(parameters('Content-Encoding: aes128gcm'), key,
    { name: 'AES-GCM', length: 128 }, false, [usage]);
  const iv = new Uint8Array(await crypto.subtle.deriveBits(parameters('Content-Encoding: nonce'), key, 96));
  return { aes, iv };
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
  const { aes, iv } = await recordKeys(key, header.subarray(0, 16), 'encrypt');
  const records = [header];
  let offset = 0;
  let index = 0;
  do {
    const end = Math.min(offset + RECORD_DATA, body.size);
    const data = new Uint8Array(end - offset + 1);
    data.set(new Uint8Array(await body.slice(offset, end).arrayBuffer()));
    data[data.length - 1] = end === body.size ? 2 : 1;
    records.push(new Blob([await crypto.subtle.encrypt({ name: 'AES-GCM', iv: nonce(iv, index++) }, aes, data)]));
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
  const { aes, iv } = await recordKeys(key, header.subarray(0, 16), 'decrypt');
  const plaintext = [];
  for (let offset = 21, index = 0; offset < body.size; offset += size, index++) {
    const end = Math.min(offset + size, body.size);
    const encoded = await body.slice(offset, end).arrayBuffer();
    const data = new Uint8Array(await crypto.subtle.decrypt({ name: 'AES-GCM', iv: nonce(iv, index) }, aes, encoded));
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
      method: 'POST', headers: { 'Content-Type': MEDIA_TYPE }, body, redirect: 'error', cache: 'no-store'
    });
    return { status: reply.status, header: name => reply.headers.get(name), body: await reply.blob() };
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
      if (xhr.responseURL !== url) {
        reject(new Error('加密接口返回了重定向'));
        return;
      }
      resolve({ status: xhr.status, header: name => xhr.getResponseHeader(name), body: xhr.response });
    });
    xhr.addEventListener('error', () => reject(new Error('加密上传失败，请检查 HTTPS 连接')));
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
    const reply = await send(base + EXCHANGE_PATH, new Blob([metadata, encrypted], { type: MEDIA_TYPE }), options.onProgress);
    if (attempt === 0 && reply.status === 409 && reply.header('X-Quick-Deploy-Key-Refresh') === 'required') {
      keys.delete(base);
      continue;
    }
    if (reply.status !== 200 || reply.header('Content-Type')?.toLowerCase() !== MEDIA_TYPE) {
      throw transportError(reply.status);
    }
    return decryptResponse(reply.body, responseKey);
  }
}
