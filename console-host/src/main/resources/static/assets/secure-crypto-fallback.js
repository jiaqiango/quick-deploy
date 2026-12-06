const SHA256_K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
]);

const SHA256_INIT = new Uint32Array([
  0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
  0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19
]);

const AES_SBOX = new Uint8Array([
  0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
  0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
  0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
  0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
  0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
  0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
  0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
  0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
  0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
  0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
  0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
  0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
  0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
  0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
  0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
  0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16
]);

const AES_RCON = new Uint8Array([0x00, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36]);

const GHASH_R4 = new Uint32Array([
  0x0000, 0x1c20, 0x3840, 0x2460, 0x7080, 0x6ca0, 0x48c0, 0x54e0,
  0xe100, 0xfd20, 0xd940, 0xc560, 0x9180, 0x8da0, 0xa9c0, 0xb5e0
]);

function rotr(value, shift) {
  return (value >>> shift) | (value << (32 - shift));
}

function sha256(data) {
  const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
  const len = bytes.length;
  const total = ((len + 9 + 63) >> 6) << 6;
  const padded = new Uint8Array(total);
  padded.set(bytes);
  padded[len] = 0x80;
  const view = new DataView(padded.buffer);
  view.setUint32(total - 8, Math.floor(len / 0x20000000) >>> 0);
  view.setUint32(total - 4, (len * 8) >>> 0);

  const state = new Uint32Array(SHA256_INIT);
  const w = new Uint32Array(64);
  for (let offset = 0; offset < total; offset += 64) {
    for (let i = 0; i < 16; i++) {
      w[i] = view.getUint32(offset + i * 4);
    }
    for (let i = 16; i < 64; i++) {
      const s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >>> 3);
      const s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >>> 10);
      w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
    }
    let [a, b, c, d, e, f, g, h] = state;
    for (let i = 0; i < 64; i++) {
      const S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
      const ch = (e & f) ^ (~e & g);
      const temp1 = (h + S1 + ch + SHA256_K[i] + w[i]) >>> 0;
      const S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
      const maj = (a & b) ^ (a & c) ^ (b & c);
      const temp2 = (S0 + maj) >>> 0;
      h = g;
      g = f;
      f = e;
      e = (d + temp1) >>> 0;
      d = c;
      c = b;
      b = a;
      a = (temp1 + temp2) >>> 0;
    }
    state[0] = (state[0] + a) >>> 0;
    state[1] = (state[1] + b) >>> 0;
    state[2] = (state[2] + c) >>> 0;
    state[3] = (state[3] + d) >>> 0;
    state[4] = (state[4] + e) >>> 0;
    state[5] = (state[5] + f) >>> 0;
    state[6] = (state[6] + g) >>> 0;
    state[7] = (state[7] + h) >>> 0;
  }

  const out = new Uint8Array(32);
  const outView = new DataView(out.buffer);
  for (let i = 0; i < 8; i++) {
    outView.setUint32(i * 4, state[i]);
  }
  return out;
}

function hmacSha256(key, message) {
  const keyBytes = key instanceof Uint8Array ? key : new Uint8Array(key);
  const msgBytes = message instanceof Uint8Array ? message : new Uint8Array(message);
  const k0 = new Uint8Array(64);
  k0.set(keyBytes.length > 64 ? sha256(keyBytes) : keyBytes);

  const inner = new Uint8Array(64 + msgBytes.length);
  const outer = new Uint8Array(64 + 32);
  for (let i = 0; i < 64; i++) {
    inner[i] = k0[i] ^ 0x36;
    outer[i] = k0[i] ^ 0x5c;
  }
  inner.set(msgBytes, 64);
  outer.set(sha256(inner), 64);
  return sha256(outer);
}

export function hkdfSha256Derive(ikm, salt, info, length) {
  const actualSalt = salt && salt.length ? salt : new Uint8Array(32);
  const infoBytes = info instanceof Uint8Array ? info : new Uint8Array(info || 0);
  const prk = hmacSha256(actualSalt, ikm);
  const n = Math.ceil(length / 32);
  if (n > 255) throw new Error('HKDF output length exceeds limit');

  const okm = new Uint8Array(n * 32);
  let prev = new Uint8Array(0);
  for (let i = 1; i <= n; i++) {
    const input = new Uint8Array(prev.length + infoBytes.length + 1);
    input.set(prev, 0);
    input.set(infoBytes, prev.length);
    input[prev.length + infoBytes.length] = i;
    prev = hmacSha256(prk, input);
    okm.set(prev, (i - 1) * 32);
  }
  return okm.subarray(0, length);
}

function readDerTlv(bytes, offset) {
  if (offset >= bytes.length) throw new Error('无效的 DER 数据');
  const tag = bytes[offset++];
  if (offset >= bytes.length) throw new Error('无效的 DER 长度');
  let len = bytes[offset++];
  if (len & 0x80) {
    const count = len & 0x7f;
    if (count === 0 || count > 4 || offset + count > bytes.length) {
      throw new Error('无效的 DER 长度编码');
    }
    len = 0;
    for (let i = 0; i < count; i++) {
      len = (len << 8) | bytes[offset++];
    }
  }
  if (len < 0 || offset + len > bytes.length) throw new Error('DER 数据长度越界');
  return { tag, start: offset, end: offset + len };
}

function bytesToBigInt(bytes) {
  let hex = '';
  for (let i = 0; i < bytes.length; i++) {
    hex += bytes[i].toString(16).padStart(2, '0');
  }
  return hex ? BigInt('0x' + hex) : 0n;
}

function bigIntToFixedBytes(value, length) {
  const out = new Uint8Array(length);
  let v = value;
  for (let i = length - 1; i >= 0 && v > 0n; i--) {
    out[i] = Number(v & 0xffn);
    v >>= 8n;
  }
  if (v > 0n) throw new Error('RSA 输出长度溢出');
  return out;
}

function modPow(base, exp, mod) {
  let result = 1n;
  let b = base % mod;
  let e = exp;
  while (e > 0n) {
    if (e & 1n) result = (result * b) % mod;
    e >>= 1n;
    if (e > 0n) b = (b * b) % mod;
  }
  return result;
}

function stripDerInteger(bytes) {
  if (bytes.length === 0 || (bytes[0] & 0x80) !== 0) {
    throw new Error('无效的 RSA 公钥整数');
  }
  let offset = 0;
  while (offset < bytes.length - 1 && bytes[offset] === 0) offset++;
  return bytes.subarray(offset);
}

export function importRsaSpki(spkiBytes) {
  const bytes = spkiBytes instanceof Uint8Array ? spkiBytes : new Uint8Array(spkiBytes);
  const outer = readDerTlv(bytes, 0);
  if (outer.tag !== 0x30 || outer.end !== bytes.length) throw new Error('无效的 SPKI 结构');
  const algId = readDerTlv(bytes, outer.start);
  if (algId.tag !== 0x30) throw new Error('无效的 SPKI 算法标识');
  const bitString = readDerTlv(bytes, algId.end);
  if (bitString.tag !== 0x03 || bitString.end !== outer.end || bitString.end - bitString.start < 2) {
    throw new Error('无效的 SPKI 公钥位串');
  }
  if (bytes[bitString.start] !== 0) throw new Error('不支持非字节对齐的 RSA 公钥');

  const keyBytes = bytes.subarray(bitString.start + 1, bitString.end);
  const rsaSeq = readDerTlv(keyBytes, 0);
  if (rsaSeq.tag !== 0x30 || rsaSeq.end !== keyBytes.length) throw new Error('无效的 RSA 公钥序列');
  const modTlv = readDerTlv(keyBytes, rsaSeq.start);
  const expTlv = readDerTlv(keyBytes, modTlv.end);
  if (modTlv.tag !== 0x02 || expTlv.tag !== 0x02 || expTlv.end !== rsaSeq.end) {
    throw new Error('无效的 RSA 公钥字段');
  }

  const nBytes = stripDerInteger(keyBytes.subarray(modTlv.start, modTlv.end));
  const eBytes = stripDerInteger(keyBytes.subarray(expTlv.start, expTlv.end));
  if (nBytes.length < 256) throw new Error('RSA 公钥模长过短');
  const n = bytesToBigInt(nBytes);
  const e = bytesToBigInt(eBytes);
  if (e < 3n) throw new Error('RSA 公钥指数无效');
  return { n, e, k: nBytes.length };
}

function mgf1Sha256(seed, length) {
  const out = new Uint8Array(length);
  const buf = new Uint8Array(seed.length + 4);
  buf.set(seed, 0);
  const view = new DataView(buf.buffer);
  for (let counter = 0, offset = 0; offset < length; counter++) {
    view.setUint32(seed.length, counter);
    const block = sha256(buf);
    const copyLen = Math.min(32, length - offset);
    out.set(block.subarray(0, copyLen), offset);
    offset += copyLen;
  }
  return out;
}

const EMPTY_LABEL_HASH = sha256(new Uint8Array(0));

export function rsaOaepSha256Encrypt(rsaKey, messageBytes, randomFn) {
  const msg = messageBytes instanceof Uint8Array ? messageBytes : new Uint8Array(messageBytes);
  const hLen = 32;
  const k = rsaKey.k;
  if (msg.length > k - 2 * hLen - 2) {
    throw new Error('RSA-OAEP 明文超出最大长度');
  }

  const dbLen = k - hLen - 1;
  const db = new Uint8Array(dbLen);
  db.set(EMPTY_LABEL_HASH, 0);
  db[dbLen - msg.length - 1] = 0x01;
  db.set(msg, dbLen - msg.length);

  const seed = randomFn(hLen);
  const dbMask = mgf1Sha256(seed, dbLen);
  for (let i = 0; i < dbLen; i++) db[i] ^= dbMask[i];

  const seedMask = mgf1Sha256(db, hLen);
  const maskedSeed = new Uint8Array(hLen);
  for (let i = 0; i < hLen; i++) maskedSeed[i] = seed[i] ^ seedMask[i];

  const em = new Uint8Array(k);
  em.set(maskedSeed, 1);
  em.set(db, 1 + hLen);

  const c = modPow(bytesToBigInt(em), rsaKey.e, rsaKey.n);
  return bigIntToFixedBytes(c, k);
}

function subWord(word) {
  return (
    (AES_SBOX[(word >>> 24) & 0xff] << 24) |
    (AES_SBOX[(word >>> 16) & 0xff] << 16) |
    (AES_SBOX[(word >>> 8) & 0xff] << 8) |
    AES_SBOX[word & 0xff]
  ) >>> 0;
}

function rotWord(word) {
  return ((word << 8) | (word >>> 24)) >>> 0;
}

function aesExpandKey(keyBytes) {
  const len = keyBytes.length;
  if (len !== 16 && len !== 24 && len !== 32) {
    throw new Error('不支持的 AES 密钥长度');
  }
  const nk = len >>> 2;
  const nr = nk + 6;
  const words = new Uint32Array(4 * (nr + 1));
  const view = new DataView(keyBytes.buffer, keyBytes.byteOffset, keyBytes.byteLength);
  for (let i = 0; i < nk; i++) {
    words[i] = view.getUint32(i * 4);
  }
  for (let i = nk; i < words.length; i++) {
    let temp = words[i - 1];
    if (i % nk === 0) {
      temp = (subWord(rotWord(temp)) ^ (AES_RCON[i / nk] << 24)) >>> 0;
    } else if (nk > 6 && i % nk === 4) {
      temp = subWord(temp);
    }
    words[i] = (words[i - nk] ^ temp) >>> 0;
  }
  return { words, nr };
}

function xtime(b) {
  return ((b << 1) ^ ((b & 0x80) ? 0x1b : 0)) & 0xff;
}

function aesEncryptBlock(rk, input, inOff, output, outOff) {
  const { words, nr } = rk;
  let s0 = ((input[inOff] << 24) | (input[inOff + 1] << 16) | (input[inOff + 2] << 8) | input[inOff + 3]) ^ words[0];
  let s1 = ((input[inOff + 4] << 24) | (input[inOff + 5] << 16) | (input[inOff + 6] << 8) | input[inOff + 7]) ^ words[1];
  let s2 = ((input[inOff + 8] << 24) | (input[inOff + 9] << 16) | (input[inOff + 10] << 8) | input[inOff + 11]) ^ words[2];
  let s3 = ((input[inOff + 12] << 24) | (input[inOff + 13] << 16) | (input[inOff + 14] << 8) | input[inOff + 15]) ^ words[3];

  for (let round = 1; round <= nr; round++) {
    const a0 = AES_SBOX[(s0 >>> 24) & 0xff];
    const a1 = AES_SBOX[(s1 >>> 16) & 0xff];
    const a2 = AES_SBOX[(s2 >>> 8) & 0xff];
    const a3 = AES_SBOX[s3 & 0xff];

    const b0 = AES_SBOX[(s1 >>> 24) & 0xff];
    const b1 = AES_SBOX[(s2 >>> 16) & 0xff];
    const b2 = AES_SBOX[(s3 >>> 8) & 0xff];
    const b3 = AES_SBOX[s0 & 0xff];

    const c0 = AES_SBOX[(s2 >>> 24) & 0xff];
    const c1 = AES_SBOX[(s3 >>> 16) & 0xff];
    const c2 = AES_SBOX[(s0 >>> 8) & 0xff];
    const c3 = AES_SBOX[s1 & 0xff];

    const d0 = AES_SBOX[(s3 >>> 24) & 0xff];
    const d1 = AES_SBOX[(s0 >>> 16) & 0xff];
    const d2 = AES_SBOX[(s1 >>> 8) & 0xff];
    const d3 = AES_SBOX[s2 & 0xff];

    const kOff = round * 4;
    if (round === nr) {
      s0 = (((a0 << 24) | (a1 << 16) | (a2 << 8) | a3) ^ words[kOff]) >>> 0;
      s1 = (((b0 << 24) | (b1 << 16) | (b2 << 8) | b3) ^ words[kOff + 1]) >>> 0;
      s2 = (((c0 << 24) | (c1 << 16) | (c2 << 8) | c3) ^ words[kOff + 2]) >>> 0;
      s3 = (((d0 << 24) | (d1 << 16) | (d2 << 8) | d3) ^ words[kOff + 3]) >>> 0;
    } else {
      const m0 = mixCol(a0, a1, a2, a3);
      const m1 = mixCol(b0, b1, b2, b3);
      const m2 = mixCol(c0, c1, c2, c3);
      const m3 = mixCol(d0, d1, d2, d3);
      s0 = (m0 ^ words[kOff]) >>> 0;
      s1 = (m1 ^ words[kOff + 1]) >>> 0;
      s2 = (m2 ^ words[kOff + 2]) >>> 0;
      s3 = (m3 ^ words[kOff + 3]) >>> 0;
    }
  }

  output[outOff] = (s0 >>> 24) & 0xff;
  output[outOff + 1] = (s0 >>> 16) & 0xff;
  output[outOff + 2] = (s0 >>> 8) & 0xff;
  output[outOff + 3] = s0 & 0xff;
  output[outOff + 4] = (s1 >>> 24) & 0xff;
  output[outOff + 5] = (s1 >>> 16) & 0xff;
  output[outOff + 6] = (s1 >>> 8) & 0xff;
  output[outOff + 7] = s1 & 0xff;
  output[outOff + 8] = (s2 >>> 24) & 0xff;
  output[outOff + 9] = (s2 >>> 16) & 0xff;
  output[outOff + 10] = (s2 >>> 8) & 0xff;
  output[outOff + 11] = s2 & 0xff;
  output[outOff + 12] = (s3 >>> 24) & 0xff;
  output[outOff + 13] = (s3 >>> 16) & 0xff;
  output[outOff + 14] = (s3 >>> 8) & 0xff;
  output[outOff + 15] = s3 & 0xff;
}

function mixCol(c0, c1, c2, c3) {
  const t = c0 ^ c1 ^ c2 ^ c3;
  const r0 = c0 ^ t ^ xtime(c0 ^ c1);
  const r1 = c1 ^ t ^ xtime(c1 ^ c2);
  const r2 = c2 ^ t ^ xtime(c2 ^ c3);
  const r3 = c3 ^ t ^ xtime(c3 ^ c0);
  return ((r0 << 24) | (r1 << 16) | (r2 << 8) | r3) >>> 0;
}

function buildGhashTable(hBytes) {
  const m0 = new Uint32Array(16);
  const m1 = new Uint32Array(16);
  const m2 = new Uint32Array(16);
  const m3 = new Uint32Array(16);
  const hv = new DataView(hBytes.buffer, hBytes.byteOffset, 16);
  m0[8] = hv.getUint32(0);
  m1[8] = hv.getUint32(4);
  m2[8] = hv.getUint32(8);
  m3[8] = hv.getUint32(12);

  for (let i = 4; i > 0; i >>= 1) {
    const p = i << 1;
    const lsb = m3[p] & 1;
    m3[i] = (m3[p] >>> 1) | (m2[p] << 31);
    m2[i] = (m2[p] >>> 1) | (m1[p] << 31);
    m1[i] = (m1[p] >>> 1) | (m0[p] << 31);
    m0[i] = (m0[p] >>> 1) ^ (lsb ? 0xe1000000 : 0);
  }
  for (let i = 1; i < 16; i++) {
    if (i === 1 || i === 2 || i === 4 || i === 8) continue;
    const hi = i & 8 ? 8 : i & 4 ? 4 : 2;
    const lo = i ^ hi;
    m0[i] = (m0[hi] ^ m0[lo]) >>> 0;
    m1[i] = (m1[hi] ^ m1[lo]) >>> 0;
    m2[i] = (m2[hi] ^ m2[lo]) >>> 0;
    m3[i] = (m3[hi] ^ m3[lo]) >>> 0;
  }
  return { m0, m1, m2, m3 };
}

function ghashBlock(table, state, block) {
  const { m0, m1, m2, m3 } = table;
  let x0 = (state[0] ^ ((block[0] << 24) | (block[1] << 16) | (block[2] << 8) | block[3])) >>> 0;
  let x1 = (state[1] ^ ((block[4] << 24) | (block[5] << 16) | (block[6] << 8) | block[7])) >>> 0;
  let x2 = (state[2] ^ ((block[8] << 24) | (block[9] << 16) | (block[10] << 8) | block[11])) >>> 0;
  let x3 = (state[3] ^ ((block[12] << 24) | (block[13] << 16) | (block[14] << 8) | block[15])) >>> 0;

  let z0 = 0, z1 = 0, z2 = 0, z3 = 0;
  const words = [x0, x1, x2, x3];
  for (let w = 3; w >= 0; w--) {
    let word = words[w];
    for (let s = 0; s < 32; s += 4) {
      const nib = (word >>> s) & 0xf;
      const rem = z3 & 0xf;
      z3 = ((z3 >>> 4) | (z2 << 28)) >>> 0;
      z2 = ((z2 >>> 4) | (z1 << 28)) >>> 0;
      z1 = ((z1 >>> 4) | (z0 << 28)) >>> 0;
      z0 = ((z0 >>> 4) ^ (GHASH_R4[rem] << 16)) >>> 0;
      if (nib !== 0) {
        z0 = (z0 ^ m0[nib]) >>> 0;
        z1 = (z1 ^ m1[nib]) >>> 0;
        z2 = (z2 ^ m2[nib]) >>> 0;
        z3 = (z3 ^ m3[nib]) >>> 0;
      }
    }
  }
  state[0] = z0;
  state[1] = z1;
  state[2] = z2;
  state[3] = z3;
}

function ghashUpdate(table, state, data) {
  if (!data || data.length === 0) return;
  const full = data.length & ~15;
  for (let offset = 0; offset < full; offset += 16) {
    ghashBlock(table, state, data.subarray(offset, offset + 16));
  }
  if (full < data.length) {
    const padded = new Uint8Array(16);
    padded.set(data.subarray(full));
    ghashBlock(table, state, padded);
  }
}

function ghashFinalize(table, state, aadLen, ctLen) {
  const lenBlock = new Uint8Array(16);
  const view = new DataView(lenBlock.buffer);
  view.setUint32(0, Math.floor(aadLen / 0x20000000) >>> 0);
  view.setUint32(4, (aadLen * 8) >>> 0);
  view.setUint32(8, Math.floor(ctLen / 0x20000000) >>> 0);
  view.setUint32(12, (ctLen * 8) >>> 0);
  ghashBlock(table, state, lenBlock);
}

function gctr(rk, j0, input, output, outOff) {
  const counter = new Uint8Array(j0);
  const view = new DataView(counter.buffer);
  let ctr = view.getUint32(12);
  const keystream = new Uint8Array(16);
  for (let offset = 0; offset < input.length; offset += 16) {
    ctr = (ctr + 1) >>> 0;
    view.setUint32(12, ctr);
    aesEncryptBlock(rk, counter, 0, keystream, 0);
    const n = Math.min(16, input.length - offset);
    for (let i = 0; i < n; i++) {
      output[outOff + offset + i] = input[offset + i] ^ keystream[i];
    }
  }
}

function initGcm(keyBytes, ivBytes) {
  if (!ivBytes || ivBytes.length !== 12) throw new Error('GCM 仅支持 12 字节 IV');
  const rk = aesExpandKey(keyBytes);
  const hBytes = new Uint8Array(16);
  aesEncryptBlock(rk, new Uint8Array(16), 0, hBytes, 0);
  const table = buildGhashTable(hBytes);
  const j0 = new Uint8Array(16);
  j0.set(ivBytes, 0);
  j0[15] = 1;
  const tagMask = new Uint8Array(16);
  aesEncryptBlock(rk, j0, 0, tagMask, 0);
  return { rk, table, j0, tagMask };
}

function computeGcmTag(table, tagMask, aad, ciphertext) {
  const state = new Uint32Array(4);
  ghashUpdate(table, state, aad);
  ghashUpdate(table, state, ciphertext);
  ghashFinalize(table, state, aad.length, ciphertext.length);
  const tag = new Uint8Array(16);
  const view = new DataView(tag.buffer);
  for (let i = 0; i < 4; i++) {
    view.setUint32(i * 4, state[i]);
  }
  for (let i = 0; i < 16; i++) {
    tag[i] ^= tagMask[i];
  }
  return tag;
}

export function aesGcmEncrypt(keyBytes, ivBytes, plaintext, aadBytes) {
  const plain = plaintext instanceof Uint8Array ? plaintext : new Uint8Array(plaintext);
  const aad = aadBytes instanceof Uint8Array ? aadBytes : new Uint8Array(aadBytes || 0);
  const { rk, table, j0, tagMask } = initGcm(keyBytes, ivBytes);

  const output = new Uint8Array(plain.length + 16);
  gctr(rk, j0, plain, output, 0);
  const tag = computeGcmTag(table, tagMask, aad, output.subarray(0, plain.length));
  output.set(tag, plain.length);
  return output;
}

export function aesGcmDecrypt(keyBytes, ivBytes, ciphertextAndTag, aadBytes) {
  const data = ciphertextAndTag instanceof Uint8Array ? ciphertextAndTag : new Uint8Array(ciphertextAndTag);
  if (data.length < 16) throw new Error('AES-GCM 密文长度无效');
  const aad = aadBytes instanceof Uint8Array ? aadBytes : new Uint8Array(aadBytes || 0);
  const { rk, table, j0, tagMask } = initGcm(keyBytes, ivBytes);

  const ctLen = data.length - 16;
  const ct = data.subarray(0, ctLen);
  const expectedTag = computeGcmTag(table, tagMask, aad, ct);
  let diff = 0;
  for (let i = 0; i < 16; i++) {
    diff |= expectedTag[i] ^ data[ctLen + i];
  }
  if (diff !== 0) throw new Error('AES-GCM 认证校验失败');

  const plaintext = new Uint8Array(ctLen);
  gctr(rk, j0, ct, plaintext, 0);
  return plaintext;
}
