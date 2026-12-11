import { test } from "node:test";
import assert from "node:assert/strict";
import { base64Url, fields, fromBase64Url, long, readFields, readLong, text, utf8 } from "../lib/e2ee/bytes.js";
import { CONTEXT, DeviceKeys, PublicKeys, SIGN, keyId, keySchedule, seal, verify } from "../lib/e2ee/crypto.js";

const fromHex = (h) => Uint8Array.from(h.match(/../g), (b) => parseInt(b, 16));
const toHex = (b) => Buffer.from(b).toString("hex");

test("fields round-trip and refuse trailing or missing bytes", () => {
  const encoded = fields(utf8("a"), new Uint8Array(0), Uint8Array.of(1, 2, 3));
  assert.deepEqual(toHex(encoded), "000161" + "0000" + "0003010203");
  assert.deepEqual(readFields(encoded).map(toHex), ["61", "", "010203"]);
  assert.equal(readFields(encoded.slice(0, -1)), null);
  assert.equal(readFields(Uint8Array.of(0)), null);
});

test("long is 8 bytes big-endian", () => {
  assert.equal(toHex(long(1_700_000_000)), "000000006553f100");
  assert.equal(readLong(long(-5)), -5);
  assert.equal(readLong(Uint8Array.of(1)), null);
});

test("text refuses empty, control characters and bad UTF-8", () => {
  assert.equal(text(utf8("Pixel 9")), "Pixel 9");
  assert.equal(text(new Uint8Array(0)), null);
  assert.equal(text(utf8("a\nb")), null);
  assert.equal(text(Uint8Array.of(0xff)), null);
});

test("base64url is unpadded and strict", () => {
  assert.equal(base64Url(Uint8Array.of(0xfb, 0xff)), "-_8");
  assert.deepEqual(fromBase64Url("-_8"), Uint8Array.of(0xfb, 0xff));
  assert.equal(fromBase64Url("a"), null);
  assert.equal(fromBase64Url("a+b"), null);
});

test("public keys must be canonical", async () => {
  const keys = await DeviceKeys.generate();
  const pk = keys.publicKeys;
  assert.ok(PublicKeys.decode(pk.encodedEncryption, pk.encodedSigning).equals(pk));
  assert.equal(PublicKeys.decode(pk.encodedEncryption + "=", pk.encodedSigning), null);
  assert.equal(PublicKeys.decode(pk.encodedEncryption, pk.encodedEncryption), null);
  assert.match(await keyId(pk.signing), /^[0-9a-f]{64}$/);
});

test("signatures are bound to their domain", async () => {
  const keys = await DeviceKeys.generate();
  const message = utf8("hello");
  const signature = await keys.sign(SIGN.MESSAGE_ENVELOPE, message);
  assert.ok(await verify(keys.publicKeys, SIGN.MESSAGE_ENVELOPE, message, signature));
  assert.ok(!(await verify(keys.publicKeys, SIGN.DEVICE_VOUCH, message, signature)));
  assert.ok(!(await verify(keys.publicKeys, SIGN.MESSAGE_ENVELOPE, utf8("hellO"), signature)));
});

test("seal and open round-trip, bound to context and associated data", async () => {
  const keys = await DeviceKeys.generate();
  const sealed = await seal(keys.publicKeys, CONTEXT.MESSAGE_PAYLOAD, utf8("header"), utf8("secret"));
  assert.equal(sealed.length, 32 + 6 + 16);
  assert.deepEqual(await keys.open(CONTEXT.MESSAGE_PAYLOAD, utf8("header"), sealed), utf8("secret"));
  await assert.rejects(keys.open(CONTEXT.PAIRING_CHALLENGE, utf8("header"), sealed));
  await assert.rejects(keys.open(CONTEXT.MESSAGE_PAYLOAD, utf8("other"), sealed));
});

// RFC 9180 A.1.1: DHKEM(X25519, HKDF-SHA256), HKDF-SHA256, AES-128-GCM, base
// mode. The app uses AES-256-GCM; only the AEAD key length and ID differ.
test("HPKE key schedule matches RFC 9180 A.1.1", async () => {
  const skE = fromHex("52c4a758a802cd8b936eceea314432798d5baf2d7e9235dc084ab1b9cfa2f736");
  const pkE = fromHex("37fda3567bdbd628e88668c3c8d7e97d1d1253b6d4ea6d44c150f741f1bf4431");
  const pkR = fromHex("3948cfe0ad1ddb695d780e59077195da6c56506b027329794ab02bca80815c4d");
  const info = fromHex("4f6465206f6e2061204772656369616e2055726e");
  const priv = await crypto.subtle.importKey(
    "jwk",
    { kty: "OKP", crv: "X25519", d: base64Url(skE), x: base64Url(pkE) },
    { name: "X25519" },
    false,
    ["deriveBits"],
  );
  const pub = await crypto.subtle.importKey("raw", pkR, { name: "X25519" }, true, []);
  const dh = new Uint8Array(await crypto.subtle.deriveBits({ name: "X25519", public: pub }, priv, 256));
  const { key, nonce } = await keySchedule(dh, pkE, pkR, info, 16);
  assert.equal(toHex(key), "4531685d41d65f03dc48f6b8302c05b0");
  assert.equal(toHex(nonce), "56d890e5accaaf011cff4b7d");

  const aes = await crypto.subtle.importKey("raw", key, "AES-GCM", false, ["encrypt"]);
  const ct = await crypto.subtle.encrypt(
    { name: "AES-GCM", iv: nonce, additionalData: fromHex("436f756e742d30") },
    aes,
    fromHex("4265617574792069732074727574682c20747275746820626561757479"),
  );
  assert.equal(
    toHex(new Uint8Array(ct)),
    "f938558b5d72f1a23810b4be2ab4f84331acc02fc97babc53a52ae8218a355a96d8770ac83d07bea87e13c512a",
  );
});
