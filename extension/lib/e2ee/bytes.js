// Byte helpers shared by the encryption code. They match the Android app's
// encodings exactly (android/core/crypto), because both sides sign and
// encrypt the same bytes.

const encoder = new TextEncoder();
const strictDecoder = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });

export const utf8 = (text) => encoder.encode(text);

export function concat(...parts) {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let at = 0;
  for (const part of parts) {
    out.set(part, at);
    at += part.length;
  }
  return out;
}

export function equal(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
  return diff === 0;
}

/** Each value as a 2-byte big-endian length, then its bytes. */
export function fields(...values) {
  const parts = [];
  for (const value of values) {
    if (value.length > 0xffff) throw new RangeError("Field too long");
    parts.push(Uint8Array.of(value.length >> 8, value.length & 0xff), value);
  }
  return concat(...parts);
}

/** Reads fields() output from [offset]; null unless it uses every byte exactly. */
export function readFields(bytes, offset = 0) {
  const out = [];
  let at = offset;
  while (at < bytes.length) {
    if (at + 2 > bytes.length) return null;
    const size = (bytes[at] << 8) | bytes[at + 1];
    at += 2;
    if (at + size > bytes.length) return null;
    out.push(bytes.slice(at, at + size));
    at += size;
  }
  return out;
}

/** An integer of seconds as 8 bytes, big-endian. */
export function long(value) {
  const out = new Uint8Array(8);
  new DataView(out.buffer).setBigInt64(0, BigInt(value));
  return out;
}

/** 8 big-endian bytes as a number; null when the length is wrong or it is too large. */
export function readLong(bytes) {
  if (bytes.length !== 8) return null;
  const value = new DataView(bytes.buffer, bytes.byteOffset, 8).getBigInt64(0);
  return value > BigInt(Number.MAX_SAFE_INTEGER) || value < BigInt(Number.MIN_SAFE_INTEGER) ? null : Number(value);
}

/** Strict UTF-8 that is not empty and has no control characters; null otherwise. */
export function text(bytes) {
  let value;
  try {
    value = strictDecoder.decode(bytes);
  } catch {
    return null;
  }
  // Kotlin's isISOControl: U+0000–U+001F and U+007F–U+009F.
  if (!value || /[\u0000-\u001f\u007f-\u009f]/.test(value)) return null;
  return value;
}

export function base64Url(bytes) {
  let binary = "";
  for (const b of bytes) binary += String.fromCharCode(b);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/** Decodes base64url, with or without padding; null when it is not valid. */
export function fromBase64Url(value) {
  if (typeof value !== "string" || !/^[A-Za-z0-9_-]*={0,2}$/.test(value)) return null;
  const plain = value.replace(/=+$/, "");
  if (plain.length % 4 === 1) return null;
  try {
    const binary = atob(plain.replace(/-/g, "+").replace(/_/g, "/"));
    return Uint8Array.from(binary, (c) => c.charCodeAt(0));
  } catch {
    return null;
  }
}

export function hex(bytes) {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

export async function sha256(bytes) {
  return new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
}

export function randomBytes(size) {
  return crypto.getRandomValues(new Uint8Array(size));
}
