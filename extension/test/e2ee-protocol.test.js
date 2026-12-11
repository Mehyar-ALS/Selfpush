import { test } from "node:test";
import assert from "node:assert/strict";
import { utf8 } from "../lib/e2ee/bytes.js";
import { DeviceKeys } from "../lib/e2ee/crypto.js";
import {
  EnvelopeFailure,
  PairingFailure,
  answerHello,
  finishScan,
  newMessageId,
  openEnvelope,
  scanCode,
  sealEnvelope,
  showCode,
  verifyVouch,
  vouch,
} from "../lib/e2ee/protocol.js";
import { PAIRING_WORDS } from "../lib/e2ee/words.js";

const NOW = 1_800_000_000;

async function identity(deviceId) {
  return { serverInstanceId: "instance-1", username: "mehyar", deviceId, keys: await DeviceKeys.generate() };
}

const rosterOf = (...ids) => (deviceId) => ids.find((i) => i.deviceId === deviceId)?.keys.publicKeys ?? null;

test("the word list is the EFF short list", () => {
  assert.equal(PAIRING_WORDS.length, 1296);
  assert.equal(new Set(PAIRING_WORDS).size, 1296);
  assert.equal(PAIRING_WORDS[0], "acid");
  assert.equal(PAIRING_WORDS.at(-1), "zoom");
});

test("pairing: both devices derive the same six words", async () => {
  const shower = await identity("browser");
  const scanner = await identity("phone");
  const roster = rosterOf(shower, scanner);

  const code = showCode(shower, NOW);
  assert.match(code.qrText, /^SELFPUSH-PAIR:[A-Za-z0-9_-]+$/);
  const scanned = await scanCode(scanner, code.qrText, roster, NOW);
  assert.ok(scanned.ok, scanned.reason);

  const answered = await answerHello(code, "phone", scanned.scan.hello, roster, NOW + 5);
  assert.ok(answered.ok, answered.reason);
  assert.equal(answered.peer.deviceId, "phone");
  assert.ok(answered.peer.keys.equals(scanner.keys.publicKeys));

  const finished = await finishScan(scanned.scan, "browser", answered.answer, NOW + 6);
  assert.ok(finished.ok, finished.reason);
  assert.equal(answered.words.length, 6);
  assert.deepEqual(finished.words, answered.words);

  const again = await answerHello(code, "phone", scanned.scan.hello, roster, NOW + 7);
  assert.equal(again.reason, PairingFailure.ALREADY_USED);
});

test("pairing: a hello is refused when the roster keys differ, the code expired, or it is changed", async () => {
  const shower = await identity("browser");
  const scanner = await identity("phone");
  const other = await identity("phone");
  const roster = rosterOf(shower, scanner);

  let code = showCode(shower, NOW);
  let scanned = await scanCode(scanner, code.qrText, roster, NOW);
  assert.equal((await answerHello(code, "phone", scanned.scan.hello, rosterOf(shower, other), NOW)).reason, PairingFailure.KEYS_DIFFER);

  code = showCode(shower, NOW);
  scanned = await scanCode(scanner, code.qrText, roster, NOW);
  assert.equal((await answerHello(code, "phone", scanned.scan.hello, roster, NOW + 301)).reason, PairingFailure.EXPIRED);

  code = showCode(shower, NOW);
  scanned = await scanCode(scanner, code.qrText, roster, NOW);
  assert.equal((await answerHello(code, "tablet", scanned.scan.hello, roster, NOW)).reason, PairingFailure.NOT_FOR_THIS_DEVICE);
  const changed = Uint8Array.from(scanned.scan.hello);
  changed[changed.length - 1] ^= 1;
  assert.equal((await answerHello(code, "phone", changed, roster, NOW)).reason, PairingFailure.INVALID);

  const otherCode = showCode(shower, NOW);
  assert.equal((await answerHello(otherCode, "phone", scanned.scan.hello, roster, NOW)).reason, PairingFailure.WRONG_OFFER);
  assert.equal((await answerHello(otherCode, "phone", utf8("nonsense"), roster, NOW)).reason, PairingFailure.NOT_A_PAIRING_CODE);
});

test("envelopes open only for the recipient and an accepted sender", async () => {
  const phone = await identity("phone");
  const browser = await identity("browser");
  const messageId = newMessageId();
  const sealed = await sealEnvelope(
    phone,
    { deviceId: "browser", keys: browser.keys.publicKeys },
    messageId,
    NOW,
    NOW + 60,
    { type: "sms", body: utf8('{"v":1}') },
  );
  const accepted = rosterOf(phone);

  const opened = await openEnvelope(browser, "phone", messageId, sealed, accepted, NOW + 1);
  assert.ok(opened.ok, opened.reason);
  assert.equal(opened.envelope.payload.type, "sms");
  assert.equal(new TextDecoder().decode(opened.envelope.payload.body), '{"v":1}');

  assert.equal((await openEnvelope(browser, "phone", messageId, sealed, () => null, NOW)).reason, EnvelopeFailure.UNKNOWN_SENDER);
  assert.equal((await openEnvelope(browser, "tablet", messageId, sealed, accepted, NOW)).reason, EnvelopeFailure.NOT_FOR_THIS_DEVICE);
  assert.equal((await openEnvelope(browser, "phone", newMessageId(), sealed, accepted, NOW)).reason, EnvelopeFailure.NOT_FOR_THIS_DEVICE);
  assert.equal((await openEnvelope(browser, "phone", messageId, sealed, accepted, NOW + 60 + 121)).reason, EnvelopeFailure.EXPIRED);
  assert.equal((await openEnvelope(browser, "phone", messageId, sealed.slice(1), accepted, NOW)).reason, EnvelopeFailure.MALFORMED);
  const changed = Uint8Array.from(sealed);
  changed[changed.length - 70] ^= 1;
  assert.equal((await openEnvelope(browser, "phone", messageId, changed, accepted, NOW)).reason, EnvelopeFailure.INVALID);
});

test("vouches verify only for the same voucher and subject", async () => {
  const phone = await identity("phone");
  const browser = await identity("browser");
  const subject = { deviceId: "browser", keys: browser.keys.publicKeys };
  const signature = await vouch(phone, subject);
  assert.ok(await verifyVouch("instance-1", "mehyar", "phone", phone.keys.publicKeys, subject, signature));
  assert.ok(!(await verifyVouch("instance-2", "mehyar", "phone", phone.keys.publicKeys, subject, signature)));
  assert.ok(!(await verifyVouch("instance-1", "mehyar", "phone", phone.keys.publicKeys, { ...subject, deviceId: "laptop" }, signature)));
});
