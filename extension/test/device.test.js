import assert from "node:assert/strict";
import { test } from "node:test";
import { saveConnection } from "../lib/connection.js";
import { e2ee } from "../lib/device.js";
import { base64Url, fromBase64Url, utf8 } from "../lib/e2ee/bytes.js";
import { DeviceKeys, PublicKeys } from "../lib/e2ee/crypto.js";
import { memoryKeystore } from "../lib/e2ee/keystore.js";
import { finishScan, newMessageId, openEnvelope, scanCode, sealEnvelope, vouch } from "../lib/e2ee/protocol.js";

const NOW = 1_800_000_000_000;
const SERVER = "https://push.example.com";

function fakeExt() {
  const data = {};
  return {
    storage: {
      local: {
        get: async (key) => (key in data ? { [key]: structuredClone(data[key]) } : {}),
        set: async (values) => Object.assign(data, structuredClone(values)),
        remove: async (keys) => [keys].flat().forEach((k) => delete data[k]),
      },
    },
  };
}

/** The crypto part of the Selfpush server, in memory. Tokens are device IDs. */
function fakeServer(names) {
  const devices = new Map(Object.entries(names).map(([id, name]) => [id, { id, name, keys: null, vouches: [] }]));
  const mailbox = [];
  const envelopes = [];
  let nextId = 1;
  const reply = (status, body) =>
    new Response(body === undefined ? null : JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
  const error = (status, code) => reply(status, { error: { code, message: code } });

  async function fetch(url, init) {
    const me = init.headers.Authorization.slice("Bearer ".length);
    const path = url.slice(SERVER.length);
    const body = init.body ? JSON.parse(init.body) : null;
    const method = init.method;
    let m;
    if (method === "GET" && path === "/api/v1/crypto/roster") {
      return reply(200, {
        server_instance_id: "instance-1",
        devices: [...devices.values()].map((d) => ({
          id: d.id,
          name: d.name,
          crypto_ready: Boolean(d.keys),
          encryption_public_key: d.keys?.encryption_public_key,
          signing_public_key: d.keys?.signing_public_key,
          vouches: d.vouches,
        })),
      });
    }
    if (method === "PUT" && (m = path.match(/^\/api\/v1\/devices\/([^/]+)\/crypto-keys$/))) {
      const d = devices.get(m[1]);
      if (d.keys) {
        const same = d.keys.encryption_public_key === body.encryption_public_key && d.keys.signing_public_key === body.signing_public_key;
        return same ? reply(204) : error(409, "CRYPTO_KEYS_ALREADY_REGISTERED");
      }
      d.keys = body;
      return reply(204);
    }
    if (method === "PUT" && (m = path.match(/^\/api\/v1\/crypto\/vouches\/([^/]+)$/))) {
      const d = devices.get(m[1]);
      d.vouches = d.vouches.filter((v) => v.by !== me).concat({ by: me, signature: body.signature });
      return reply(204);
    }
    if (path === "/api/v1/crypto/pairing-messages") {
      if (method === "POST") {
        mailbox.push({ from: me, to: body.to, body: body.body });
        return reply(204);
      }
      const mine = mailbox.filter((x) => x.to === me);
      mailbox.splice(0, mailbox.length, ...mailbox.filter((x) => x.to !== me));
      return reply(200, { messages: mine.map(({ from, body }) => ({ from, body })) });
    }
    if (path === "/api/v1/crypto/envelopes") {
      if (method === "POST") {
        for (const e of body.envelopes) {
          envelopes.push({ id: nextId++, from: me, to: e.to, message_id: body.message_id, expires_at: body.expires_at, body: e.body });
        }
        return reply(204);
      }
      return reply(200, { envelopes: envelopes.filter((e) => e.to === me).map(({ to, ...e }) => e) });
    }
    if (method === "DELETE" && (m = path.match(/^\/api\/v1\/crypto\/envelopes\/(\d+)$/))) {
      const i = envelopes.findIndex((e) => e.id === Number(m[1]) && e.to === me);
      envelopes.splice(i, 1);
      return reply(204);
    }
    throw new Error("unexpected " + method + " " + path);
  }

  /** Another device of the account, run by the test. */
  async function device(id) {
    const keys = await DeviceKeys.generate();
    devices.get(id).keys = { encryption_public_key: keys.publicKeys.encodedEncryption, signing_public_key: keys.publicKeys.encodedSigning };
    return { serverInstanceId: "instance-1", username: "mehyar", deviceId: id, keys };
  }

  return { fetch, devices, mailbox, envelopes, device };
}

async function setup() {
  const server = fakeServer({ browser: "Firefox", phone: "Pixel", tablet: "Tablet" });
  const ext = fakeExt();
  await saveConnection(ext, { server: SERVER, token: "browser", deviceId: "browser", deviceName: "Firefox", username: "mehyar" });
  const device = e2ee(ext, { keystore: memoryKeystore(), fetchImpl: server.fetch, now: () => NOW, locks: null });
  return { server, ext, device };
}

const rosterKeysOf = (server) => (id) => {
  const k = server.devices.get(id)?.keys;
  return k ? PublicKeys.decode(k.encryption_public_key, k.signing_public_key) : null;
};

/** Pairs the browser with [phone]: the phone scans the browser's code. */
async function pair(server, device, phone) {
  const code = await device.startPairing();
  const scanned = await scanCode(phone, code.qrText, rosterKeysOf(server), NOW / 1000);
  assert.ok(scanned.ok);
  server.mailbox.push({ from: phone.deviceId, to: "browser", body: base64Url(scanned.scan.hello) });
  const check = await device.checkForHello(code);
  const answer = server.mailbox.find((x) => x.to === phone.deviceId);
  const finished = await finishScan(scanned.scan, "browser", fromBase64Url(answer.body), NOW / 1000);
  assert.ok(finished.ok);
  assert.deepEqual(check.words, finished.words);
  assert.equal(check.name, "Pixel");
  return check;
}

let sealed = 1000;

async function sealTo(server, from, type, text, messageId = newMessageId()) {
  const browser = server.devices.get("browser").keys;
  const recipient = { deviceId: "browser", keys: PublicKeys.decode(browser.encryption_public_key, browser.signing_public_key) };
  const now = NOW / 1000;
  const bytes = await sealEnvelope(from, recipient, messageId, now, now + 600, { type, body: utf8(text) });
  server.envelopes.push({ id: ++sealed, from: from.deviceId, to: "browser", message_id: base64Url(messageId), expires_at: now + 600, body: base64Url(bytes) });
  return messageId;
}

test("pairing pins the phone and vouches for it", async () => {
  const { server, device } = await setup();
  const phone = await server.device("phone");
  const check = await pair(server, device, phone);
  await device.confirm(check);

  const peers = await device.peers();
  assert.equal(peers.find((p) => p.id === "phone").status, "PAIRED");
  assert.equal(peers.find((p) => p.id === "tablet").status, "NOT_READY");
  assert.deepEqual(server.devices.get("phone").vouches.map((v) => v.by), ["browser"]);
});

test("a device that a paired phone vouched for joins", async () => {
  const { server, device } = await setup();
  const phone = await server.device("phone");
  await device.confirm(await pair(server, device, phone));
  const tablet = await server.device("tablet");
  const signature = await vouch(phone, { deviceId: "tablet", keys: tablet.keys.publicKeys });
  server.devices.get("tablet").vouches.push({ by: "phone", signature: base64Url(signature) });

  const joined = [];
  await device.receive({ joined: (name, by) => joined.push([name, by]) });
  assert.deepEqual(joined, [["Tablet", "Pixel"]]);
  const peers = await device.peers();
  assert.equal(peers.find((p) => p.id === "tablet").vouchedByName, "Pixel");
});

test("each message is handled once; one from an unpaired device waits", async () => {
  const { server, device } = await setup();
  const phone = await server.device("phone");
  await device.confirm(await pair(server, device, phone));
  const tablet = await server.device("tablet");

  const handled = [];
  const handle = (from, name, type, body) => handled.push([from, name, type, new TextDecoder().decode(body)]);
  const id = await sealTo(server, phone, "test", "hello");
  await sealTo(server, tablet, "test", "too early");
  await device.receive({ handle });
  // The phone sends the same message again: it is acknowledged, not shown.
  await sealTo(server, phone, "test", "hello", id);
  await device.receive({ handle });

  assert.deepEqual(handled, [["phone", "Pixel", "test", "hello"]]);
  assert.deepEqual(server.envelopes.map((e) => e.from), ["tablet"]);
});

test("queued payloads reach the phone; expired ones are dropped", async () => {
  const { server, device } = await setup();
  const phone = await server.device("phone");
  await device.confirm(await pair(server, device, phone));

  await device.enqueue("phone", "sms-send", JSON.stringify({ v: 1, id: "c1" }), 900);
  await device.enqueue("tablet", "sms-send", "{}", 900);
  const failed = [];
  await device.receive({ failed: (item, code) => failed.push([item.to, code]) });

  assert.deepEqual(failed, [["tablet", "NOT_PAIRED"]]);
  assert.equal((await device.state()).outgoing.length, 0);
  const sent = server.envelopes.filter((e) => e.to === "phone");
  assert.equal(sent.length, 1);
  const browserKeys = server.devices.get("browser").keys;
  const opened = await openEnvelope(
    phone, "browser", fromBase64Url(sent[0].message_id), fromBase64Url(sent[0].body),
    (id) => (id === "browser" ? PublicKeys.decode(browserKeys.encryption_public_key, browserKeys.signing_public_key) : null),
    NOW / 1000,
  );
  assert.ok(opened.ok, opened.reason);
  assert.equal(opened.envelope.payload.type, "sms-send");
});

test("keys the server already holds for this browser can't be replaced", async () => {
  const { server, device } = await setup();
  server.devices.get("browser").keys = { encryption_public_key: "a", signing_public_key: "b" };
  const error = await device.ensureKeys().catch((e) => e);
  assert.equal(error.code, "KEYS_LOST");
});
