// Device keys, signatures and HPKE, matching the Android app's DeviceKeys.kt.
// Keys: X25519 for encryption, Ed25519 for signatures, 32 raw bytes each.
// HPKE: RFC 9180 base mode, DHKEM(X25519, HKDF-SHA256), HKDF-SHA256,
// AES-256-GCM. The ciphertext is the encapsulated key, then the AEAD output.

import { base64Url, concat, equal, fromBase64Url, hex, randomBytes, sha256, utf8 } from "./bytes.js";

export const KEY_SIZE = 32;

export const SIGN = Object.freeze({
  PAIRING_TRANSCRIPT: "selfpush/e2ee/v1/sign/pairing-transcript",
  MESSAGE_ENVELOPE: "selfpush/e2ee/v1/sign/message-envelope",
  DEVICE_VOUCH: "selfpush/e2ee/v1/sign/device-vouch",
});

export const CONTEXT = Object.freeze({
  PAIRING_CHALLENGE: "selfpush/e2ee/v1/hpke/pairing-challenge",
  MESSAGE_PAYLOAD: "selfpush/e2ee/v1/hpke/message-payload",
});

const subtle = () => crypto.subtle;

/** Label, a zero byte, then the data. */
const domainSeparated = (label, data) => concat(utf8(label), Uint8Array.of(0), data);

/** True when this browser has X25519 and Ed25519 in WebCrypto. */
export async function supported() {
  try {
    await subtle().generateKey({ name: "X25519" }, false, ["deriveBits"]);
    await subtle().generateKey({ name: "Ed25519" }, false, ["sign", "verify"]);
    return true;
  } catch {
    return false;
  }
}

/** A device's public keys. Holding them does not make a device trusted. */
export class PublicKeys {
  constructor(encryption, signing) {
    if (encryption.length !== KEY_SIZE || signing.length !== KEY_SIZE) throw new RangeError("Public keys must be 32 bytes");
    if (equal(encryption, signing)) throw new RangeError("Encryption and signing keys must differ");
    this.encryption = Uint8Array.from(encryption);
    this.signing = Uint8Array.from(signing);
    Object.freeze(this);
  }

  get encodedEncryption() {
    return base64Url(this.encryption);
  }

  get encodedSigning() {
    return base64Url(this.signing);
  }

  equals(other) {
    return other instanceof PublicKeys && equal(this.encryption, other.encryption) && equal(this.signing, other.signing);
  }

  /** Parses the server's unpadded base64url keys; null unless both are canonical and 32 bytes. */
  static decode(encryption, signing) {
    const e = decodeKey(encryption);
    const s = decodeKey(signing);
    if (!e || !s || equal(e, s)) return null;
    return new PublicKeys(e, s);
  }
}

function decodeKey(value) {
  const bytes = fromBase64Url(value);
  if (!bytes || bytes.length !== KEY_SIZE || base64Url(bytes) !== value) return null;
  return bytes;
}

/** Lowercase hex SHA-256 of a raw public key, as the server reports it. */
export async function keyId(publicKey) {
  return hex(await sha256(publicKey));
}

/**
 * This device's private keys, as WebCrypto keys. The private halves are
 * created non-extractable, so script can use them but never read them.
 */
export class DeviceKeys {
  constructor(encryption, signing, publicKeys) {
    this.encryption = encryption; // CryptoKeyPair, X25519
    this.signing = signing; // CryptoKeyPair, Ed25519
    this.publicKeys = publicKeys;
    Object.freeze(this);
  }

  static async generate({ extractable = false } = {}) {
    const encryption = await subtle().generateKey({ name: "X25519" }, extractable, ["deriveBits"]);
    const signing = await subtle().generateKey({ name: "Ed25519" }, extractable, ["sign", "verify"]);
    return DeviceKeys.fromPairs(encryption, signing);
  }

  /** Rebuilds the keys from stored CryptoKeyPairs. */
  static async fromPairs(encryption, signing) {
    const e = new Uint8Array(await subtle().exportKey("raw", encryption.publicKey));
    const s = new Uint8Array(await subtle().exportKey("raw", signing.publicKey));
    return new DeviceKeys(encryption, signing, new PublicKeys(e, s));
  }

  async sign(domain, message) {
    return new Uint8Array(await subtle().sign({ name: "Ed25519" }, this.signing.privateKey, domainSeparated(domain, message)));
  }

  /** Opens a ciphertext made by seal() for this device. Throws if anything was changed. */
  async open(context, associated, ciphertext) {
    if (ciphertext.length < KEY_SIZE + 16) throw new Error("Ciphertext too short");
    const enc = ciphertext.subarray(0, KEY_SIZE);
    const ephemeral = await subtle().importKey("raw", enc, { name: "X25519" }, true, []);
    const dh = new Uint8Array(await subtle().deriveBits({ name: "X25519", public: ephemeral }, this.encryption.privateKey, 256));
    const { key, nonce } = await keySchedule(dh, enc, this.publicKeys.encryption, domainSeparated(context, associated), 32);
    const aes = await subtle().importKey("raw", key, "AES-GCM", false, ["decrypt"]);
    return new Uint8Array(await subtle().decrypt({ name: "AES-GCM", iv: nonce }, aes, ciphertext.subarray(KEY_SIZE)));
  }
}

/** Checks a signature made by DeviceKeys.sign() in [domain]. */
export async function verify(signer, domain, message, signature) {
  if (signature.length !== 64) return false;
  try {
    const key = await subtle().importKey("raw", signer.signing, { name: "Ed25519" }, false, ["verify"]);
    return await subtle().verify({ name: "Ed25519" }, key, signature, domainSeparated(domain, message));
  } catch {
    return false;
  }
}

/**
 * Encrypts to one recipient. [associated] is bound as HPKE info; the same
 * bytes are needed to open it. This gives privacy only: it does not prove the sender.
 */
export async function seal(recipient, context, associated, plaintext) {
  const ephemeral = await subtle().generateKey({ name: "X25519" }, false, ["deriveBits"]);
  return sealWith(ephemeral, recipient.encryption, domainSeparated(context, associated), plaintext, 32);
}

async function sealWith(ephemeral, recipientPublic, info, plaintext, keyLength) {
  const enc = new Uint8Array(await subtle().exportKey("raw", ephemeral.publicKey));
  const recipient = await subtle().importKey("raw", recipientPublic, { name: "X25519" }, true, []);
  const dh = new Uint8Array(await subtle().deriveBits({ name: "X25519", public: recipient }, ephemeral.privateKey, 256));
  const { key, nonce } = await keySchedule(dh, enc, recipientPublic, info, keyLength);
  const aes = await subtle().importKey("raw", key, "AES-GCM", false, ["encrypt"]);
  const sealed = new Uint8Array(await subtle().encrypt({ name: "AES-GCM", iv: nonce }, aes, plaintext));
  return concat(enc, sealed);
}

// RFC 9180 identifiers: DHKEM(X25519, HKDF-SHA256), HKDF-SHA256, and the AEAD
// (AES-256-GCM is 0x0002; the RFC test vector A.1 uses AES-128-GCM, 0x0001).
const KEM_SUITE = concat(utf8("KEM"), Uint8Array.of(0x00, 0x20));
const hpkeSuite = (keyLength) => concat(utf8("HPKE"), Uint8Array.of(0x00, 0x20, 0x00, 0x01, 0x00, keyLength === 32 ? 0x02 : 0x01));

/** The HPKE base-mode key and nonce. Exported for the RFC 9180 tests. */
export async function keySchedule(dh, enc, recipientPublic, info, keyLength) {
  const eaePrk = await labeledExtract(KEM_SUITE, new Uint8Array(0), "eae_prk", dh);
  const shared = await labeledExpand(KEM_SUITE, eaePrk, "shared_secret", concat(enc, recipientPublic), 32);
  const suite = hpkeSuite(keyLength);
  const pskIdHash = await labeledExtract(suite, new Uint8Array(0), "psk_id_hash", new Uint8Array(0));
  const infoHash = await labeledExtract(suite, new Uint8Array(0), "info_hash", info);
  const context = concat(Uint8Array.of(0), pskIdHash, infoHash);
  const secret = await labeledExtract(suite, shared, "secret", new Uint8Array(0));
  return {
    key: await labeledExpand(suite, secret, "key", context, keyLength),
    nonce: await labeledExpand(suite, secret, "base_nonce", context, 12),
  };
}

const HPKE_V1 = utf8("HPKE-v1");

function labeledExtract(suite, salt, label, ikm) {
  return extract(salt, concat(HPKE_V1, suite, utf8(label), ikm));
}

function labeledExpand(suite, prk, label, info, length) {
  return expand(prk, concat(Uint8Array.of(length >> 8, length & 0xff), HPKE_V1, suite, utf8(label), info), length);
}

async function hmac(key, data) {
  // An empty HMAC key is the same as 32 zero bytes, and WebCrypto refuses empty keys.
  const raw = key.length === 0 ? new Uint8Array(32) : key;
  const k = await subtle().importKey("raw", raw, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return new Uint8Array(await subtle().sign("HMAC", k, data));
}

const extract = (salt, ikm) => hmac(salt, ikm);

async function expand(prk, info, length) {
  const out = [];
  let previous = new Uint8Array(0);
  for (let i = 1, size = 0; size < length; i++) {
    previous = await hmac(prk, concat(previous, info, Uint8Array.of(i)));
    out.push(previous);
    size += previous.length;
  }
  return concat(...out).slice(0, length);
}

export { randomBytes };
