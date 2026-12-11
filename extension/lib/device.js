// This browser as an end-to-end encrypted device: its keys, the devices it
// paired with, and the encrypted envelopes it sends and receives. A port of
// the Android app's DeviceKeysRepository, PairingRepository and
// EncryptedMessages; keep the rules in step with them.
//
// The server stores and forwards envelopes but can't read them. A device is
// trusted only once pinned here: by pairing with it (both screens show the
// same words), or because a device pinned here vouched for it.

import { ApiError, client } from "./api.js";
import { connection } from "./connection.js";
import { base64Url, fromBase64Url } from "./e2ee/bytes.js";
import { DeviceKeys, PublicKeys, supported } from "./e2ee/crypto.js";
import { indexedDbKeystore } from "./e2ee/keystore.js";
import {
  CLOCK_SKEW_SECONDS,
  EnvelopeFailure,
  STALE_PAIRING_FAILURES,
  answerHello,
  newMessageId,
  openEnvelope,
  sealEnvelope,
  showCode,
  verifyVouch,
  vouch,
} from "./e2ee/protocol.js";

const KEY = "e2ee";
const LOCK = "selfpush-e2ee";

const MESSAGES = {
  NOT_CONNECTED: "This browser is not connected to Selfpush yet.",
  NOT_SUPPORTED: "This browser can't encrypt messages. Update it to Chrome 137 or Firefox 130, or later.",
  NOT_READY: "Pair this browser with your phone first.",
  KEYS_LOST: "This browser lost its encryption keys. Disconnect it in Settings, connect it again, then pair it again.",
  OWN_KEYS_DIFFER: "The server lists other encryption keys for this browser. Disconnect it in Settings and connect it again.",
  KEYS_DIFFER: "That device's keys changed while pairing. Show a new code and try again.",
  KEYS_CHANGED: "That device was paired before with other keys. Forget it under Your phones in Settings, then pair again.",
  PEER_UNAVAILABLE: "That device is no longer on your account, or it has no encryption keys.",
  NOT_PAIRED: "That phone is not paired with this browser.",
  EXPIRED: "The code expired. Show a new code.",
  UNKNOWN_DEVICE: "The server does not list the device that scanned the code. Try again.",
  INVALID: "Pairing failed a security check. Show a new code and try again.",
  WRONG_SERVER: "That code is for another Selfpush server.",
  WRONG_ACCOUNT: "That code is for another account.",
};

export class E2eeError extends Error {
  constructor(code) {
    super(MESSAGES[code] ?? "Something went wrong. Try again.");
    this.name = "E2eeError";
    this.code = code;
  }
}

const emptyState = () => ({
  pins: [],
  outgoing: [],
  seen: {},
  sharing: {},
  mirror: { show: false, received: {} },
});

function normalize(stored) {
  const s = { ...emptyState(), ...(stored ?? {}) };
  s.mirror = { ...emptyState().mirror, ...(s.mirror ?? {}) };
  return s;
}

/** The keys the roster lists for [deviceId], or null. */
export function keysOf(roster, deviceId) {
  const device = roster.devices.find((d) => d.id === deviceId);
  if (!device?.encryption_public_key || !device.signing_public_key) return null;
  return PublicKeys.decode(device.encryption_public_key, device.signing_public_key);
}

const pinKeys = (pin) => PublicKeys.decode(pin.enc, pin.sig);

/**
 * The encrypted-device layer for the WebExtension API [ext]. Options exist
 * for the tests: [keystore], [fetchImpl], [now] in milliseconds, and
 * [locks], a Web Locks manager or null.
 */
export function e2ee(ext, options = {}) {
  const keystore = options.keystore ?? indexedDbKeystore;
  const fetchImpl = options.fetchImpl;
  const nowMs = options.now ?? (() => Date.now());
  const nowSeconds = () => Math.floor(nowMs() / 1000);
  const locks = "locks" in options ? options.locks : globalThis.navigator?.locks;

  const exclusive = (fn) => (locks ? locks.request(LOCK, fn) : fn());

  async function state() {
    return normalize((await ext.storage.local.get(KEY))[KEY]);
  }

  /** Runs [change] on the stored state and saves it. Returns what [change] returns. */
  function update(change) {
    return exclusive(async () => {
      const current = await state();
      const result = await change(current);
      await ext.storage.local.set({ [KEY]: current });
      return result;
    });
  }

  async function session() {
    const c = await connection(ext);
    if (!c) throw new E2eeError("NOT_CONNECTED");
    return { c, api: client(c.server, c.token, fetchImpl) };
  }

  // ------------------------------------------------------------------ Keys

  async function stored(deviceId) {
    const record = await keystore.load();
    if (!record || record.deviceId !== deviceId) return null;
    return { record, keys: await DeviceKeys.fromPairs(record.encryption, record.signing) };
  }

  async function generate(deviceId) {
    const keys = await DeviceKeys.generate();
    const record = { deviceId, encryption: keys.encryption, signing: keys.signing, registered: false };
    await keystore.save(record);
    return { record, keys };
  }

  /** Makes this browser's keys and registers them with the server, once. */
  async function ensureKeys() {
    const { c, api } = await session();
    if (!(await supported())) throw new E2eeError("NOT_SUPPORTED");
    let k = (await stored(c.deviceId)) ?? (await generate(c.deviceId));
    if (k.record.registered) return k.keys;
    for (let attempt = 0; ; attempt++) {
      try {
        const pub = k.keys.publicKeys;
        await api.registerKeys(c.deviceId, pub.encodedEncryption, pub.encodedSigning);
        break;
      } catch (error) {
        if (error.code === "CRYPTO_KEYS_ALREADY_REGISTERED") throw new E2eeError("KEYS_LOST");
        if (error.code === "CRYPTO_KEY_IN_USE" && attempt === 0) {
          k = await generate(c.deviceId);
          continue;
        }
        throw error;
      }
    }
    await keystore.save({ ...k.record, registered: true });
    return k.keys;
  }

  /** True when this browser has registered keys, so it can pair and receive. */
  async function ready() {
    const c = await connection(ext);
    if (!c) return false;
    return Boolean((await stored(c.deviceId))?.record.registered);
  }

  /** This browser's identity and a fresh roster. */
  async function context() {
    const { c, api } = await session();
    const k = await stored(c.deviceId);
    if (!k?.record.registered) throw new E2eeError("NOT_READY");
    const roster = await api.roster();
    const listed = keysOf(roster, c.deviceId);
    if (!listed || !listed.equals(k.keys.publicKeys)) throw new E2eeError("OWN_KEYS_DIFFER");
    const me = { serverInstanceId: roster.server_instance_id, username: c.username, deviceId: c.deviceId, keys: k.keys };
    return { api, roster, me };
  }

  // ------------------------------------------------------------- Trust

  /** The devices this browser accepts now: pinned, and listed with the same keys. */
  function trustOf(ctx, s) {
    const pins = new Map(s.pins.map((p) => [p.deviceId, p]));
    const accepted = new Map();
    const names = new Map();
    for (const device of ctx.roster.devices) {
      names.set(device.id, device.name);
      if (device.id === ctx.me.deviceId) continue;
      const pin = pins.get(device.id);
      const keys = keysOf(ctx.roster, device.id);
      if (pin && keys && keys.equals(pinKeys(pin))) accepted.set(device.id, keys);
    }
    for (const pin of s.pins) if (!names.has(pin.deviceId)) names.set(pin.deviceId, pin.name);
    return { me: ctx.me, accepted, name: (id) => names.get(id) ?? id };
  }

  /** Pins [keys] for [deviceId]. Returns "added", "already" or "conflict"; a pin is never replaced. */
  function pin(deviceId, name, keys, voucher) {
    return update((s) => {
      const existing = s.pins.find((p) => p.deviceId === deviceId);
      if (existing) return keys.equals(pinKeys(existing)) ? "already" : "conflict";
      const record = { deviceId, name, enc: keys.encodedEncryption, sig: keys.encodedSigning, pairedAt: nowMs() };
      if (voucher) Object.assign(record, { vouchedBy: voucher.id, vouchedByName: voucher.name });
      s.pins.push(record);
      return "added";
    });
  }

  /**
   * Accepts every device that an accepted device vouched for, repeating
   * until nothing changes, and calls [joined](name, pairedBy) for each new
   * one. Then publishes this browser's vouch for each device it accepted.
   */
  async function refresh(ctx, joined = () => {}) {
    const { roster, me, api } = ctx;
    const listed = new Set(roster.devices.map((d) => d.id));
    const s = await update((current) => {
      // A phone removed from the account no longer shares its texts. Its pin
      // stays, so Paired devices shows it as gone until it is forgotten.
      for (const id of Object.keys(current.sharing)) if (!listed.has(id)) delete current.sharing[id];
      return current;
    });
    const pins = new Map(s.pins.map((p) => [p.deviceId, p]));
    const accepted = new Map();
    for (const device of roster.devices) {
      const p = pins.get(device.id);
      const keys = keysOf(roster, device.id);
      if (p && keys && keys.equals(pinKeys(p))) accepted.set(device.id, keys);
    }
    let changed = true;
    while (changed) {
      changed = false;
      for (const device of roster.devices) {
        if (device.id === me.deviceId || accepted.has(device.id) || pins.has(device.id)) continue;
        const keys = keysOf(roster, device.id);
        if (!keys) continue;
        let voucher = null;
        for (const v of device.vouches ?? []) {
          const voucherKeys = accepted.get(v.by);
          const signature = fromBase64Url(v.signature ?? "");
          if (!voucherKeys || !signature) continue;
          const subject = { deviceId: device.id, keys };
          if (await verifyVouch(me.serverInstanceId, me.username, v.by, voucherKeys, subject, signature)) {
            voucher = v;
            break;
          }
        }
        if (!voucher) continue;
        const voucherName = roster.devices.find((d) => d.id === voucher.by).name;
        if ((await pin(device.id, device.name, keys, { id: voucher.by, name: voucherName })) === "added") {
          joined(device.name, voucherName);
        }
        accepted.set(device.id, keys);
        changed = true;
      }
    }
    for (const [id, keys] of accepted) {
      const device = roster.devices.find((d) => d.id === id);
      if ((device.vouches ?? []).some((v) => v.by === me.deviceId)) continue;
      const signature = await vouch(me, { deviceId: id, keys });
      await api.vouch(id, base64Url(signature)).catch(() => {});
    }
  }

  /**
   * The account's other devices with their pairing state: PAIRED, UNPAIRED,
   * NOT_READY (no keys yet), KEYS_CHANGED, or GONE (pinned, no longer listed).
   */
  async function peers() {
    const { c, api } = await session();
    const roster = await api.roster();
    const s = await state();
    const pins = new Map(s.pins.map((p) => [p.deviceId, p]));
    const listed = roster.devices.filter((d) => d.id !== c.deviceId).map((device) => {
      const keys = keysOf(roster, device.id);
      const p = pins.get(device.id);
      let status = "UNPAIRED";
      if (p && !(keys && keys.equals(pinKeys(p)))) status = "KEYS_CHANGED";
      else if (p) status = "PAIRED";
      else if (!keys) status = "NOT_READY";
      return { id: device.id, name: device.name, status, vouchedByName: p?.vouchedByName ?? null };
    });
    const gone = s.pins
      .filter((p) => !roster.devices.some((d) => d.id === p.deviceId))
      .map((p) => ({ id: p.deviceId, name: p.name, status: "GONE", vouchedByName: p.vouchedByName ?? null }));
    return [...listed, ...gone];
  }

  /** Forgets a pinned device, and anything it shared. */
  function forgetDevice(deviceId) {
    return update((s) => {
      s.pins = s.pins.filter((p) => p.deviceId !== deviceId);
      delete s.sharing[deviceId];
      delete s.mirror.received[deviceId];
      s.outgoing = s.outgoing.filter((o) => o.to !== deviceId);
    });
  }

  // ----------------------------------------------------------- Pairing

  /** A new code for this browser to show; earlier pairing messages are dropped. */
  async function startPairing() {
    await ensureKeys();
    const ctx = await context();
    await ctx.api.takePairingMessages();
    return showCode(ctx.me, nowSeconds());
  }

  /**
   * Checks for a hello from the device that scanned [code], and answers it.
   * Returns { words, name, peer }, or null while none has arrived.
   */
  async function checkForHello(code) {
    const { api } = await session();
    const messages = await api.takePairingMessages();
    if (messages.length === 0) return null;
    const ctx = await context();
    const s = await state();
    for (const message of messages) {
      const body = fromBase64Url(message.body ?? "");
      if (!body) continue;
      const result = await answerHello(code, message.from, body, (id) => keysOf(ctx.roster, id), nowSeconds());
      if (!result.ok) {
        if (STALE_PAIRING_FAILURES.has(result.reason)) continue;
        throw new E2eeError(result.reason);
      }
      const existing = s.pins.find((p) => p.deviceId === result.peer.deviceId);
      if (existing && !result.peer.keys.equals(pinKeys(existing))) throw new E2eeError("KEYS_CHANGED");
      await api.sendPairingMessage(message.from, base64Url(result.answer));
      const name = ctx.roster.devices.find((d) => d.id === result.peer.deviceId).name;
      return { words: result.words, name, peer: result.peer };
    }
    return null;
  }

  /**
   * Accepts the peer once the user saw the same words on both screens. The
   * peer must still be listed with the same keys. Then vouches for it.
   */
  async function confirm(check, joined) {
    const ctx = await context();
    const listed = ctx.roster.devices.find((d) => d.id === check.peer.deviceId);
    const keys = listed && keysOf(ctx.roster, listed.id);
    if (!keys) throw new E2eeError("PEER_UNAVAILABLE");
    if (!keys.equals(check.peer.keys)) throw new E2eeError("KEYS_DIFFER");
    if ((await pin(listed.id, listed.name, keys, null)) === "conflict") throw new E2eeError("KEYS_CHANGED");
    // A failure here only delays vouching: the next receive tries again.
    await refresh(await context(), joined).catch(() => {});
  }

  // ----------------------------------------------------------- Sending

  /** Seals one payload to each of [to] (a Map of id → keys) and stores all envelopes or none. */
  async function send(api, me, to, type, body, lifetimeSeconds) {
    const now = nowSeconds();
    const messageId = newMessageId();
    const expiresAt = now + lifetimeSeconds;
    const envelopes = [];
    for (const [id, keys] of to) {
      const bytes = await sealEnvelope(me, { deviceId: id, keys }, messageId, now, expiresAt, { type, body });
      envelopes.push({ to: id, body: base64Url(bytes) });
    }
    const post = () => api.sendEnvelopes(base64Url(messageId), expiresAt, envelopes);
    try {
      await post();
    } catch (error) {
      // A retry repeats the exact same bytes, so the server stores the send once.
      if (!(error instanceof ApiError) || error.code !== "NETWORK") throw error;
      await post();
    }
  }

  /** Queues [body] (a string of JSON) of [type] for device [to]. */
  function enqueue(to, type, body, lifetimeSeconds) {
    return update((s) => {
      s.outgoing.push({ to, type, body, expiresAt: nowSeconds() + lifetimeSeconds });
    });
  }

  /**
   * Sends the queue in order. A payload for a device that is no longer
   * accepted, or one that expired, is dropped. Calls [failed](item, code)
   * for each one dropped. Stops at the first failure that a retry may fix.
   */
  async function flush(ctx, trust, failed = () => {}) {
    for (;;) {
      const s = await state();
      const item = s.outgoing[0];
      if (!item) return true;
      const now = nowSeconds();
      const keys = trust.accepted.get(item.to);
      let dropped = null;
      if (item.expiresAt <= now) dropped = "EXPIRED";
      else if (!keys) dropped = "NOT_PAIRED";
      else {
        try {
          const body = new TextEncoder().encode(item.body);
          await send(ctx.api, ctx.me, new Map([[item.to, keys]]), item.type, body, item.expiresAt - now);
        } catch (error) {
          if (error.code === "RECIPIENT_UNAVAILABLE") dropped = "PEER_UNAVAILABLE";
          else return false;
        }
      }
      await update((current) => {
        const i = current.outgoing.findIndex((o) => o.to === item.to && o.body === item.body && o.type === item.type);
        if (i >= 0) current.outgoing.splice(i, 1);
      });
      if (dropped) failed(item, dropped);
    }
  }

  // --------------------------------------------------------- Receiving

  /**
   * One receive cycle: accepts newly vouched devices, sends the queue, then
   * opens each waiting envelope. Each one is recorded as seen before it is
   * acknowledged, so a repeat is never handled twice. One from a device not
   * accepted yet stays on the server until vouching accepts it or it expires.
   * [handle](from, fromName, type, body) runs for each new payload.
   */
  async function receive({ handle, joined, failed } = {}) {
    if (!(await ready())) return;
    const ctx = await context();
    await refresh(ctx, joined);
    const trust = trustOf(ctx, await state());
    await flush(ctx, trust, failed);
    const handled = new Set();
    for (;;) {
      const waiting = (await ctx.api.envelopes()).filter((e) => !handled.has(e.id));
      if (waiting.length === 0) return;
      let progress = false;
      for (const envelope of waiting) {
        handled.add(envelope.id);
        const messageId = fromBase64Url(envelope.message_id ?? "");
        const body = fromBase64Url(envelope.body ?? "");
        const now = nowSeconds();
        const result = messageId && body
          ? await openEnvelope(ctx.me, envelope.from, messageId, body, (id) => trust.accepted.get(id) ?? null, now)
          : { ok: false, reason: EnvelopeFailure.MALFORMED };
        if (!result.ok && result.reason === EnvelopeFailure.UNKNOWN_SENDER) continue;
        progress = true;
        if (result.ok) {
          const opened = result.envelope;
          const seenKey = opened.senderId + ":" + base64Url(opened.messageId);
          const fresh = await update((s) => {
            for (const [k, until] of Object.entries(s.seen)) if (until < now) delete s.seen[k];
            if (seenKey in s.seen) return false;
            s.seen[seenKey] = opened.expiresAt + CLOCK_SKEW_SECONDS;
            return true;
          });
          if (fresh && handle) {
            try {
              await handle(opened.senderId, trust.name(opened.senderId), opened.payload.type, opened.payload.body);
            } catch (error) {
              console.error("Selfpush could not handle a " + opened.payload.type + " message", error);
            }
          }
        }
        await ctx.api.acknowledge(envelope.id);
      }
      // Only envelopes from devices not accepted yet are left: stop.
      if (!progress) return;
    }
  }

  /** The accepted phones that can receive [type] now, with their names. */
  async function trusted() {
    const ctx = await context();
    return trustOf(ctx, await state());
  }

  /** Forgets keys and state; used when this browser disconnects. */
  async function clear() {
    await keystore.clear().catch(() => {});
    await ext.storage.local.remove(KEY);
  }

  return {
    state,
    update,
    ready,
    ensureKeys,
    peers,
    forgetDevice,
    startPairing,
    checkForHello,
    confirm,
    enqueue,
    receive,
    trusted,
    clear,
  };
}
