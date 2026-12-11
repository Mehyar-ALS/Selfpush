// Encrypted envelopes, one-scan pairing and vouching: a port of the Android
// app's Envelopes.kt and Pairing.kt. Both apps must produce and accept the
// same bytes, so keep this file in step with them. Protocol decisions are in
// docs/adr/0001-e2ee-for-every-account.md, 0002-vouching-for-paired-devices.md
// and 0003-browser-extension-as-a-paired-device.md.
//
// An identity is { serverInstanceId, username, deviceId, keys: DeviceKeys }.
// A peer is { deviceId, keys: PublicKeys }.

import { base64Url, concat, equal, fields, fromBase64Url, long, randomBytes, readFields, readLong, sha256, text, utf8 } from "./bytes.js";
import { CONTEXT, KEY_SIZE, PublicKeys, SIGN, seal, verify } from "./crypto.js";
import { PAIRING_WORDS } from "./words.js";

// ---------------------------------------------------------------- Envelopes

export const MESSAGE_ID_SIZE = 16;
export const MAX_BODY_SIZE = 16 * 1024;
export const CLOCK_SKEW_SECONDS = 120;
const ENVELOPE_VERSION = 1;
const PAYLOAD_TYPE = /^[a-z0-9-]{1,64}$/;

export const EnvelopeFailure = Object.freeze({
  MALFORMED: "MALFORMED",
  NOT_FOR_THIS_DEVICE: "NOT_FOR_THIS_DEVICE",
  UNKNOWN_SENDER: "UNKNOWN_SENDER",
  EXPIRED: "EXPIRED",
  INVALID: "INVALID",
});

export const newMessageId = () => randomBytes(MESSAGE_ID_SIZE);

function headerValues(h) {
  return [
    utf8(h.serverInstanceId), utf8(h.username),
    utf8(h.senderId), h.senderKeyId,
    utf8(h.recipientId), h.recipientKeyId,
    h.messageId, long(h.issuedAt), long(h.expiresAt),
  ];
}

const envelopeSigned = (header, ciphertext) =>
  fields(utf8("selfpush/e2ee/v1/envelope"), fields(...headerValues(header)), ciphertext);

/** One envelope from [me] to [recipient]; the same messageId goes to every recipient of one send. */
export async function sealEnvelope(me, recipient, messageId, issuedAt, expiresAt, payload) {
  if (messageId.length !== MESSAGE_ID_SIZE) throw new RangeError("Message IDs are 16 bytes");
  if (!PAYLOAD_TYPE.test(payload.type)) throw new RangeError("Payload types are short lowercase words");
  if (payload.body.length > MAX_BODY_SIZE) throw new RangeError("Payload too large");
  if (expiresAt <= issuedAt) throw new RangeError("An envelope must expire after it is issued");
  if (recipient.deviceId === me.deviceId) throw new RangeError("A device can't send to itself");
  const header = {
    serverInstanceId: me.serverInstanceId,
    username: me.username,
    senderId: me.deviceId,
    senderKeyId: await sha256(me.keys.publicKeys.signing),
    recipientId: recipient.deviceId,
    recipientKeyId: await sha256(recipient.keys.encryption),
    messageId,
    issuedAt,
    expiresAt,
  };
  const ciphertext = await seal(recipient.keys, CONTEXT.MESSAGE_PAYLOAD, fields(...headerValues(header)), fields(utf8(payload.type), payload.body));
  const signature = await me.keys.sign(SIGN.MESSAGE_ENVELOPE, envelopeSigned(header, ciphertext));
  return concat(Uint8Array.of(ENVELOPE_VERSION), fields(...headerValues(header), ciphertext, signature));
}

/**
 * Checks and opens an envelope the server listed as sent by [from] with
 * [messageId]. [acceptedKeys](deviceId) gives the keys this device accepted
 * for an active device, or null. Returns { ok: true, envelope } or { ok: false, reason }.
 */
export async function openEnvelope(me, from, messageId, envelope, acceptedKeys, nowSeconds) {
  const failed = (reason) => ({ ok: false, reason });
  if (envelope.length === 0 || envelope[0] !== ENVELOPE_VERSION) return failed(EnvelopeFailure.MALFORMED);
  const parts = readFields(envelope, 1);
  if (!parts || parts.length !== 11) return failed(EnvelopeFailure.MALFORMED);
  const header = {
    serverInstanceId: text(parts[0]),
    username: text(parts[1]),
    senderId: text(parts[2]),
    senderKeyId: parts[3],
    recipientId: text(parts[4]),
    recipientKeyId: parts[5],
    messageId: parts[6],
    issuedAt: readLong(parts[7]),
    expiresAt: readLong(parts[8]),
  };
  if ([header.serverInstanceId, header.username, header.senderId, header.recipientId, header.issuedAt, header.expiresAt].includes(null)) {
    return failed(EnvelopeFailure.MALFORMED);
  }
  const ciphertext = parts[9];
  const signature = parts[10];
  if (header.messageId.length !== MESSAGE_ID_SIZE) return failed(EnvelopeFailure.MALFORMED);

  const mine = me.keys.publicKeys;
  if (
    header.serverInstanceId !== me.serverInstanceId ||
    header.username !== me.username ||
    header.recipientId !== me.deviceId ||
    !equal(header.recipientKeyId, await sha256(mine.encryption)) ||
    header.senderId !== from ||
    header.senderId === me.deviceId ||
    !equal(header.messageId, messageId)
  ) {
    return failed(EnvelopeFailure.NOT_FOR_THIS_DEVICE);
  }
  const senderKeys = acceptedKeys(header.senderId);
  if (!senderKeys || !equal(header.senderKeyId, await sha256(senderKeys.signing))) return failed(EnvelopeFailure.UNKNOWN_SENDER);
  if (!(await verify(senderKeys, SIGN.MESSAGE_ENVELOPE, envelopeSigned(header, ciphertext), signature))) {
    return failed(EnvelopeFailure.INVALID);
  }
  if (
    header.expiresAt <= header.issuedAt ||
    nowSeconds > header.expiresAt + CLOCK_SKEW_SECONDS ||
    header.issuedAt > nowSeconds + CLOCK_SKEW_SECONDS
  ) {
    return failed(EnvelopeFailure.EXPIRED);
  }
  let plaintext;
  try {
    plaintext = await me.keys.open(CONTEXT.MESSAGE_PAYLOAD, fields(...headerValues(header)), ciphertext);
  } catch {
    return failed(EnvelopeFailure.INVALID);
  }
  const inner = readFields(plaintext);
  if (!inner || inner.length !== 2 || inner[1].length > MAX_BODY_SIZE) return failed(EnvelopeFailure.INVALID);
  const type = text(inner[0]);
  if (!type || !PAYLOAD_TYPE.test(type)) return failed(EnvelopeFailure.INVALID);
  return {
    ok: true,
    envelope: {
      senderId: header.senderId,
      messageId: header.messageId,
      issuedAt: header.issuedAt,
      expiresAt: header.expiresAt,
      payload: { type, body: inner[1] },
    },
  };
}

// ------------------------------------------------------------------ Pairing

export const CODE_LIFETIME_SECONDS = 300;
export const WORD_COUNT = 6;
const QR_PREFIX = "SELFPUSH-PAIR:";
const PAIRING_VERSION = 2;
const CODE = 1;
const HELLO = 2;
const ANSWER = 3;
const NONCE_SIZE = 32;
const CHALLENGE_SIZE = 32;

export const PairingFailure = Object.freeze({
  NOT_A_PAIRING_CODE: "NOT_A_PAIRING_CODE",
  WRONG_STEP: "WRONG_STEP",
  WRONG_SERVER: "WRONG_SERVER",
  WRONG_ACCOUNT: "WRONG_ACCOUNT",
  NOT_FOR_THIS_DEVICE: "NOT_FOR_THIS_DEVICE",
  WRONG_OFFER: "WRONG_OFFER",
  EXPIRED: "EXPIRED",
  UNKNOWN_DEVICE: "UNKNOWN_DEVICE",
  KEYS_DIFFER: "KEYS_DIFFER",
  INVALID: "INVALID",
  ALREADY_USED: "ALREADY_USED",
});

/** Failures that mean the message belongs to another code or scan: skip it and keep waiting. */
export const STALE_PAIRING_FAILURES = new Set([
  PairingFailure.WRONG_OFFER,
  PairingFailure.WRONG_STEP,
  PairingFailure.NOT_A_PAIRING_CODE,
  PairingFailure.NOT_FOR_THIS_DEVICE,
  PairingFailure.ALREADY_USED,
]);

const failure = (reason) => ({ ok: false, reason });
const message = (kind, ...values) => concat(Uint8Array.of(PAIRING_VERSION, kind), fields(...values));

function parse(bytes, kind, count) {
  if (bytes.length < 2 || bytes[0] !== PAIRING_VERSION) return failure(PairingFailure.NOT_A_PAIRING_CODE);
  if (bytes[1] !== kind) {
    return failure(bytes[1] >= CODE && bytes[1] <= ANSWER ? PairingFailure.WRONG_STEP : PairingFailure.NOT_A_PAIRING_CODE);
  }
  const values = readFields(bytes, 2);
  if (!values || values.length !== count) return failure(PairingFailure.NOT_A_PAIRING_CODE);
  return { ok: true, values };
}

function pairingKeys(encryption, signing) {
  if (encryption.length !== KEY_SIZE || signing.length !== KEY_SIZE || equal(encryption, signing)) return null;
  return new PublicKeys(encryption, signing);
}

const challengeContext = (me, showerId, scannerId, sender, nonce, scannerNonce, expiresAt) =>
  fields(
    utf8(`selfpush/e2ee/v2/pairing/${sender}-challenge`),
    utf8(me.serverInstanceId), utf8(me.username), utf8(showerId), utf8(scannerId),
    nonce, scannerNonce, long(expiresAt),
  );

const helloSigned = (me, showerId, showerKeys, scannerId, scannerKeys, nonce, scannerNonce, expiresAt, sealedHash) =>
  fields(
    utf8("selfpush/e2ee/v2/pairing/hello"),
    utf8(me.serverInstanceId), utf8(me.username),
    utf8(showerId), showerKeys.encryption, showerKeys.signing,
    utf8(scannerId), scannerKeys.encryption, scannerKeys.signing,
    nonce, scannerNonce, long(expiresAt), sealedHash,
  );

const transcriptOf = (me, showerId, showerKeys, scannerId, scannerKeys, nonce, scannerNonce, expiresAt, helloHash, answerHash) =>
  fields(
    utf8("selfpush/e2ee/v2/pairing/transcript"),
    utf8(me.serverInstanceId), utf8(me.username),
    utf8(showerId), showerKeys.encryption, showerKeys.signing,
    utf8(scannerId), scannerKeys.encryption, scannerKeys.signing,
    nonce, scannerNonce, long(expiresAt), helloHash, answerHash,
  );

const proofOf = (challenge, transcript) => sha256(fields(utf8("selfpush/e2ee/v2/pairing/response"), challenge, transcript));

export async function pairingWords(transcript, scannerChallenge, showerChallenge) {
  const digest = await sha256(fields(utf8("selfpush/e2ee/v1/pairing/words"), transcript, scannerChallenge, showerChallenge));
  let value = BigInt("0x" + Array.from(digest, (b) => b.toString(16).padStart(2, "0")).join(""));
  const size = BigInt(PAIRING_WORDS.length);
  const words = [];
  for (let i = 0; i < WORD_COUNT; i++) {
    words.push(PAIRING_WORDS[Number(value % size)]);
    value /= size;
  }
  return words;
}

/** A new code for this device to show. Keep it in memory only; one hello can use it. */
export function showCode(me, nowSeconds) {
  const nonce = randomBytes(NONCE_SIZE);
  const expiresAt = nowSeconds + CODE_LIFETIME_SECONDS;
  const mine = me.keys.publicKeys;
  const qrText = QR_PREFIX + base64Url(
    message(CODE, utf8(me.serverInstanceId), utf8(me.username), utf8(me.deviceId), mine.encryption, mine.signing, nonce, long(expiresAt)),
  );
  return { me, nonce, expiresAt, qrText, used: false };
}

/**
 * Answers a hello that [from] sent through the server for [code].
 * [rosterKeys](deviceId) gives the keys the server lists for an active
 * device, or null. Returns { ok: true, answer, words, peer } or { ok: false, reason }.
 */
export async function answerHello(code, from, hello, rosterKeys, nowSeconds) {
  const parsed = parse(hello, HELLO, 8);
  if (!parsed.ok) return parsed;
  const [peerIdBytes, peerEnc, peerSig, toIdBytes, nonce, peerNonce, peerSealed, signature] = parsed.values;
  const peerId = text(peerIdBytes);
  const toId = text(toIdBytes);
  const peerKeys = pairingKeys(peerEnc, peerSig);
  if (!peerId || !toId || !peerKeys || peerNonce.length !== NONCE_SIZE) return failure(PairingFailure.NOT_A_PAIRING_CODE);

  const me = code.me;
  if (toId !== me.deviceId || peerId !== from || peerId === me.deviceId) return failure(PairingFailure.NOT_FOR_THIS_DEVICE);
  if (!equal(nonce, code.nonce)) return failure(PairingFailure.WRONG_OFFER);
  if (code.used) return failure(PairingFailure.ALREADY_USED);
  code.used = true;
  if (nowSeconds > code.expiresAt) return failure(PairingFailure.EXPIRED);
  const listed = rosterKeys(peerId);
  if (!listed) return failure(PairingFailure.UNKNOWN_DEVICE);
  if (!listed.equals(peerKeys)) return failure(PairingFailure.KEYS_DIFFER);

  const mine = me.keys.publicKeys;
  const signed = helloSigned(me, me.deviceId, mine, peerId, peerKeys, code.nonce, peerNonce, code.expiresAt, await sha256(peerSealed));
  if (!(await verify(peerKeys, SIGN.PAIRING_TRANSCRIPT, signed, signature))) return failure(PairingFailure.INVALID);
  let peerChallenge;
  try {
    peerChallenge = await me.keys.open(
      CONTEXT.PAIRING_CHALLENGE,
      challengeContext(me, me.deviceId, peerId, "scanner", code.nonce, peerNonce, code.expiresAt),
      peerSealed,
    );
  } catch {
    return failure(PairingFailure.INVALID);
  }
  if (peerChallenge.length !== CHALLENGE_SIZE) return failure(PairingFailure.INVALID);

  const challenge = randomBytes(CHALLENGE_SIZE);
  const sealed = await seal(
    peerKeys,
    CONTEXT.PAIRING_CHALLENGE,
    challengeContext(me, me.deviceId, peerId, "shower", code.nonce, peerNonce, code.expiresAt),
    challenge,
  );
  const transcript = transcriptOf(
    me, me.deviceId, mine, peerId, peerKeys, code.nonce, peerNonce, code.expiresAt, await sha256(peerSealed), await sha256(sealed),
  );
  const answer = message(
    ANSWER,
    utf8(me.deviceId), utf8(peerId), code.nonce, peerNonce, sealed,
    await proofOf(peerChallenge, transcript), await me.keys.sign(SIGN.PAIRING_TRANSCRIPT, transcript),
  );
  return {
    ok: true,
    answer,
    words: await pairingWords(transcript, peerChallenge, challenge),
    peer: { deviceId: peerId, keys: peerKeys },
  };
}

/**
 * The scanning side: reads a scanned code and makes the hello. The extension
 * only shows codes; this half exists so the tests can pair two devices.
 */
export async function scanCode(me, scanned, rosterKeys, nowSeconds) {
  if (!scanned.startsWith(QR_PREFIX)) return failure(PairingFailure.NOT_A_PAIRING_CODE);
  const bytes = fromBase64Url(scanned.slice(QR_PREFIX.length));
  if (!bytes) return failure(PairingFailure.NOT_A_PAIRING_CODE);
  const parsed = parse(bytes, CODE, 7);
  if (!parsed.ok) return parsed;
  const [instanceBytes, usernameBytes, peerIdBytes, enc, sig, nonce, expiresBytes] = parsed.values;
  const instance = text(instanceBytes);
  const username = text(usernameBytes);
  const peerId = text(peerIdBytes);
  const peerKeys = pairingKeys(enc, sig);
  const expiresAt = readLong(expiresBytes);
  if (!instance || !username || !peerId || !peerKeys || nonce.length !== NONCE_SIZE || expiresAt === null) {
    return failure(PairingFailure.NOT_A_PAIRING_CODE);
  }
  if (instance !== me.serverInstanceId) return failure(PairingFailure.WRONG_SERVER);
  if (username !== me.username) return failure(PairingFailure.WRONG_ACCOUNT);
  if (peerId === me.deviceId) return failure(PairingFailure.NOT_FOR_THIS_DEVICE);
  if (nowSeconds > expiresAt + CLOCK_SKEW_SECONDS || expiresAt - nowSeconds > CODE_LIFETIME_SECONDS + CLOCK_SKEW_SECONDS) {
    return failure(PairingFailure.EXPIRED);
  }
  const listed = rosterKeys(peerId);
  if (!listed) return failure(PairingFailure.UNKNOWN_DEVICE);
  if (!listed.equals(peerKeys)) return failure(PairingFailure.KEYS_DIFFER);

  const myNonce = randomBytes(NONCE_SIZE);
  const challenge = randomBytes(CHALLENGE_SIZE);
  const sealed = await seal(peerKeys, CONTEXT.PAIRING_CHALLENGE, challengeContext(me, peerId, me.deviceId, "scanner", nonce, myNonce, expiresAt), challenge);
  const mine = me.keys.publicKeys;
  const signature = await me.keys.sign(
    SIGN.PAIRING_TRANSCRIPT,
    helloSigned(me, peerId, peerKeys, me.deviceId, mine, nonce, myNonce, expiresAt, await sha256(sealed)),
  );
  const hello = message(HELLO, utf8(me.deviceId), mine.encryption, mine.signing, utf8(peerId), nonce, myNonce, sealed, signature);
  return {
    ok: true,
    scan: { me, peer: { deviceId: peerId, keys: peerKeys }, nonce, myNonce, expiresAt, challenge, challengeHash: await sha256(sealed), hello, used: false },
  };
}

/** The scanning side: checks the answer [from] sent for [scan]. */
export async function finishScan(scan, from, answer, nowSeconds) {
  const parsed = parse(answer, ANSWER, 7);
  if (!parsed.ok) return parsed;
  const [peerIdBytes, toIdBytes, nonce, myNonce, peerSealed, proof, signature] = parsed.values;
  const peerId = text(peerIdBytes);
  const toId = text(toIdBytes);
  if (!peerId || !toId) return failure(PairingFailure.NOT_A_PAIRING_CODE);
  const me = scan.me;
  if (toId !== me.deviceId || peerId !== from) return failure(PairingFailure.NOT_FOR_THIS_DEVICE);
  if (peerId !== scan.peer.deviceId || !equal(nonce, scan.nonce) || !equal(myNonce, scan.myNonce)) return failure(PairingFailure.WRONG_OFFER);
  if (scan.used) return failure(PairingFailure.ALREADY_USED);
  scan.used = true;
  if (nowSeconds > scan.expiresAt + CLOCK_SKEW_SECONDS) return failure(PairingFailure.EXPIRED);
  const peerKeys = scan.peer.keys;
  const transcript = transcriptOf(
    me, peerId, peerKeys, me.deviceId, me.keys.publicKeys, scan.nonce, scan.myNonce, scan.expiresAt, scan.challengeHash, await sha256(peerSealed),
  );
  if (!(await verify(peerKeys, SIGN.PAIRING_TRANSCRIPT, transcript, signature))) return failure(PairingFailure.INVALID);
  if (!equal(proof, await proofOf(scan.challenge, transcript))) return failure(PairingFailure.INVALID);
  let peerChallenge;
  try {
    peerChallenge = await me.keys.open(
      CONTEXT.PAIRING_CHALLENGE,
      challengeContext(me, peerId, me.deviceId, "shower", scan.nonce, scan.myNonce, scan.expiresAt),
      peerSealed,
    );
  } catch {
    return failure(PairingFailure.INVALID);
  }
  if (peerChallenge.length !== CHALLENGE_SIZE) return failure(PairingFailure.INVALID);
  return { ok: true, words: await pairingWords(transcript, scan.challenge, peerChallenge), peer: scan.peer };
}

// ----------------------------------------------------------------- Vouching

const vouchStatement = (serverInstanceId, username, voucherId, subject) =>
  fields(
    utf8("selfpush/e2ee/v1/vouch"),
    utf8(serverInstanceId), utf8(username), utf8(voucherId),
    utf8(subject.deviceId), subject.keys.encryption, subject.keys.signing,
  );

/** [me]'s signature over [subject]'s ID and keys. */
export function vouch(me, subject) {
  if (subject.deviceId === me.deviceId) throw new RangeError("A device can't vouch for itself");
  return me.keys.sign(SIGN.DEVICE_VOUCH, vouchStatement(me.serverInstanceId, me.username, me.deviceId, subject));
}

/** True when [signature] is [voucherId]'s vouch, made with [voucherKeys], for [subject]. */
export async function verifyVouch(serverInstanceId, username, voucherId, voucherKeys, subject, signature) {
  return voucherId !== subject.deviceId &&
    verify(voucherKeys, SIGN.DEVICE_VOUCH, vouchStatement(serverInstanceId, username, voucherId, subject), signature);
}
