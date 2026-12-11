// What paired phones and this browser say to each other inside encrypted
// envelopes: shared texts and mirrored notifications. A port of the Android
// app's Sms.kt, SmsBrowse.kt, Mirroring.kt and MirrorActions.kt; keep the
// JSON in step with them. Every payload is version 1; unknown keys are ignored.

import { base64Url, randomBytes } from "./e2ee/bytes.js";

export const TYPE = Object.freeze({
  TEST: "test",
  SMS: "sms",
  SMS_SEND: "sms-send",
  SMS_STATUS: "sms-status",
  SMS_SHARE: "sms-share",
  SMS_QUERY: "sms-query",
  SMS_ANSWER: "sms-answer",
  MIRROR: "notifications",
  ACTION: "notification-action",
  RESULT: "notification-result",
});

/** Envelope lifetimes, in seconds. */
export const LIFETIME = Object.freeze({
  TEST: 24 * 60 * 60,
  ACTION: 15 * 60,
  SMS_QUERY: 2 * 60,
});

export const MAX_TEXT = 2000;
export const MAX_SEARCH = 64;

/** How long a mirrored item is remembered after its last change. */
const REMEMBER_SECONDS = 24 * 60 * 60 + 2 * 60 * 60;

/** 16 random bytes in base64url, for commands and questions. */
export const newId = () => base64Url(randomBytes(16));

const decoder = new TextDecoder("utf-8", { fatal: true });

/** The JSON object in [body], when it is version 1; otherwise null. */
function decode(body) {
  try {
    const value = JSON.parse(decoder.decode(body));
    return value && typeof value === "object" && !Array.isArray(value) && (value.v ?? 1) === 1 ? value : null;
  } catch {
    return null;
  }
}

const isText = (v) => typeof v === "string";
const isNumber = (v) => typeof v === "number" && Number.isFinite(v);
const optional = (v, check) => v === undefined || v === null || check(v);

export const encode = (value) => new TextEncoder().encode(JSON.stringify({ v: 1, ...value }));

// ------------------------------------------------------------------- Texts

/** SmsText: a new text on the sharing phone. */
export function decodeText(body) {
  const t = decode(body);
  if (!t || !isText(t.id) || !isText(t.address) || !isText(t.text) || !isNumber(t.at)) return null;
  if (!optional(t.name, isText) || !optional(t.sim, isNumber) || !optional(t.simName, isText)) return null;
  return t;
}

/** SmsStatus: how a send from this browser went. */
export function decodeStatus(body) {
  const s = decode(body);
  if (!s || !isText(s.command) || !isText(s.to) || !isText(s.outcome)) return null;
  return s;
}

/** SmsShareNotice: a phone started (on) or stopped sharing its texts. */
export function decodeNotice(body) {
  const n = decode(body);
  if (!n || typeof n.on !== "boolean") return null;
  return { on: n.on, sims: simsOf(n.sims), defaultSim: isNumber(n.defaultSim) ? n.defaultSim : null };
}

function simsOf(value) {
  if (!Array.isArray(value)) return [];
  return value.filter((s) => s && isNumber(s.id) && isText(s.name)).map((s) => ({ id: s.id, name: s.name }));
}

/** SmsAnswer: a sharing phone's answer to a question from this browser. */
export function decodeAnswer(body) {
  const a = decode(body);
  if (!a || !isText(a.query) || !isText(a.outcome)) return null;
  const list = (v) => (Array.isArray(v) ? v.filter((x) => x && typeof x === "object") : []);
  return {
    query: a.query,
    outcome: a.outcome,
    conversations: list(a.conversations),
    messages: list(a.messages),
    contacts: list(a.contacts),
    more: a.more === true,
    sims: Array.isArray(a.sims) ? simsOf(a.sims) : null,
    defaultSim: isNumber(a.defaultSim) ? a.defaultSim : null,
  };
}

/** SmsSendCommand: a text for [phone] to send. Returns { id, body }. */
export function sendCommand(to, text, sim, nowMs) {
  const id = newId();
  const command = { id, to, text: text.slice(0, MAX_TEXT), sentAt: nowMs };
  if (isNumber(sim)) command.sim = sim;
  return { id, body: encode(command) };
}

/**
 * SmsQuery: the recent conversations, or with [thread] that conversation's
 * messages older than [before], or with [search] matching contacts.
 */
export function query({ thread, before, search } = {}, nowMs) {
  const id = newId();
  const q = { id, sentAt: nowMs };
  if (isNumber(thread)) q.thread = thread;
  if (isNumber(before)) q.before = before;
  if (isText(search)) q.search = search.slice(0, MAX_SEARCH);
  return { id, body: encode(q) };
}

// One-time codes: 4 to 8 digits on their own, or 3 and 3 split by a space
// or a dash; not part of a phone number, a date, a time or an amount.
const CODE = /(?<![\d+\-/:.,])(\d{3}[ -]\d{3}|\d{4,8})(?![\d\-/:]|[.,]\d)/;

/** The one-time code in [text], digits only; or null. */
export function findCode(text) {
  const match = CODE.exec(text ?? "");
  return match ? match[1].replace(/\D/g, "") : null;
}

/**
 * True when two addresses are the same phone number: the same text, or both
 * made only of digits and punctuation, with at least 7 digits and the same
 * last 9. Matches samePhoneNumber in the Android app's SmsBrowse.kt.
 */
export function samePhoneNumber(a, b) {
  if (a.toLowerCase() === b.toLowerCase()) return true;
  const x = a.replace(/\D/g, "");
  const y = b.replace(/\D/g, "");
  if (x.length < 7 || y.length < 7) return false;
  const letters = (s) => s.replace(/[^\p{L}\p{N}]/gu, "").length;
  if (x.length !== letters(a) || y.length !== letters(b)) return false;
  return x.slice(-9) === y.slice(-9);
}

// ---------------------------------------------------------- Notifications

/** MirrorBatch: { seq, snapshot, upserts: [MirrorItem], removes: [id] }. */
export function decodeBatch(body) {
  const b = decode(body);
  if (!b || !isNumber(b.seq)) return null;
  const upserts = (Array.isArray(b.upserts) ? b.upserts : []).filter(
    (i) => i && isText(i.id) && isText(i.pkg) && isText(i.app) && isNumber(i.postedAt),
  ).map((i) => ({
    id: i.id,
    pkg: i.pkg,
    app: i.app,
    title: isText(i.title) ? i.title : null,
    text: isText(i.text) ? i.text : null,
    postedAt: i.postedAt,
    private: i.private === true,
    actions: (Array.isArray(i.actions) ? i.actions : [])
      .filter((a) => a && isNumber(a.index) && isText(a.title))
      .map((a) => ({ index: a.index, title: a.title, input: a.input === true })),
    dismiss: i.dismiss === true,
  }));
  const removes = (Array.isArray(b.removes) ? b.removes : []).filter(isText);
  return { seq: b.seq, snapshot: b.snapshot === true, upserts, removes };
}

/**
 * Applies [batch] to what this browser knows about one sender's items,
 * { id: { seq, live, at } }. A change applies only when it is newer than the
 * last change to that item, so a late or repeated batch changes nothing.
 * Returns { known, show: [MirrorItem], hide: [id] }.
 */
export function applyBatch(known, batch, nowSeconds) {
  const next = {};
  for (const [id, item] of Object.entries(known ?? {})) {
    if (item.at >= nowSeconds - REMEMBER_SECONDS) next[id] = item;
  }
  const show = [];
  const hide = [];
  const newer = (id) => (next[id]?.seq ?? -Infinity) < batch.seq;
  if (batch.snapshot) {
    const listed = new Set(batch.upserts.map((i) => i.id));
    for (const [id, entry] of Object.entries(next)) {
      if (entry.live && !listed.has(id) && entry.seq < batch.seq) {
        next[id] = { seq: batch.seq, live: false, at: nowSeconds };
        hide.push(id);
      }
    }
  }
  for (const id of batch.removes) {
    if (newer(id)) {
      if (next[id]?.live) hide.push(id);
      next[id] = { seq: batch.seq, live: false, at: nowSeconds };
    }
  }
  for (const item of batch.upserts) {
    if (newer(item.id)) {
      next[item.id] = { seq: batch.seq, live: true, at: nowSeconds };
      show.push(item);
    }
  }
  return { known: next, show, hide };
}

/** ActionCommand: Dismiss ([action] null) or one button of a mirrored item. Returns { id, body }. */
export function actionCommand(item, action, title, text, nowMs) {
  const id = newId();
  const command = { id, item, sentAt: nowMs };
  if (isNumber(action)) command.action = action;
  if (isText(title)) command.title = title;
  if (isText(text)) command.text = text.slice(0, MAX_TEXT);
  return { id, body: encode(command) };
}

/** ActionResult: how a command on a mirrored item went. */
export function decodeResult(body) {
  const r = decode(body);
  if (!r || !isText(r.command) || !isText(r.item) || !isText(r.outcome)) return null;
  return r;
}
