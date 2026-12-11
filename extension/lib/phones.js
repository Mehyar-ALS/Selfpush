// What this browser does with the encrypted messages from paired phones:
// shared texts, mirrored notifications and the answers to its questions.
// Each function stores what changed and returns what to show; the background
// page shows it. A port of the receiving side of the Android app's Sms.kt
// and Mirroring.kt.
//
// Texts and mirrored notifications are kept only while the browser runs
// (storage.session), never on disk.

import {
  LIFETIME,
  TYPE,
  actionCommand,
  applyBatch,
  decodeAnswer,
  decodeBatch,
  decodeNotice,
  decodeResult,
  decodeStatus,
  decodeText,
  findCode,
  query,
  sendCommand,
} from "./payloads.js";

/** storage.session keys. */
export const SESSION = Object.freeze({
  /** Recent texts, newest first: [{ phone, phoneName, id, address, name, text, at, sim, simName }]. */
  TEXTS: "texts",
  /** Live mirrored notifications: { phoneId: { itemId: MirrorItem with phoneName } }. */
  MIRRORED: "mirrored",
  /** What each notification's click and buttons do: { notificationId: { click, buttons } }. */
  ALERTS: "alerts",
});

const RECENT_MS = 24 * 60 * 60 * 1000;
const MAX_TEXTS = 200;

const STATUS_MESSAGES = {
  FAILED: "The phone could not send it.",
  NOT_ALLOWED: "The phone no longer shares its texts.",
  EXPIRED: "It reached the phone too late, so the phone did not send it.",
  UNKNOWN: "The phone stopped while sending. It may or may not have gone.",
  NOT_PAIRED: "That phone is no longer paired with this browser.",
  PEER_UNAVAILABLE: "That phone is no longer on your account.",
};

const RESULT_MESSAGES = {
  GONE: "The notification is no longer on the phone.",
  NOT_ALLOWED: "The phone does not let your other devices use its notifications.",
  EXPIRED: "It reached the phone too late.",
  UNSUPPORTED: "The phone can't do that from another device.",
  FAILED: "The app on the phone did not accept it.",
  UNKNOWN: "The phone could not tell if it worked.",
  NOT_PAIRED: "That phone is no longer paired with this browser.",
  PEER_UNAVAILABLE: "That phone is no longer on your account.",
};

/** Why a text was not sent, or null when it was. */
export const statusMessage = (outcome) => (outcome === "SENT" ? null : STATUS_MESSAGES[outcome] ?? STATUS_MESSAGES.UNKNOWN);

/** Why an action on a mirrored notification did not happen, or null when it did. */
export const resultMessage = (outcome) => (outcome === "DONE" ? null : RESULT_MESSAGES[outcome] ?? RESULT_MESSAGES.UNKNOWN);

/** The texts page for a conversation with [address] on [phone]. */
export const textsUrl = (phone, address) =>
  "texts.html?" + new URLSearchParams(address ? { phone, address } : { phone });

export const mirrorUrl = (phone, item) => "notifications.html#" + encodeURIComponent(phone + ":" + item);

const decodeUtf8 = (body) => {
  try {
    return new TextDecoder("utf-8", { fatal: true }).decode(body);
  } catch {
    return null;
  }
};

async function session(ext, key, fallback) {
  return (await ext.storage.session.get(key))[key] ?? fallback;
}

/**
 * Handles one payload [type] with [body] (bytes) from paired device [from],
 * named [fromName]. Returns { notes, clears, events }: notifications to show,
 * notification IDs to close, and messages for open extension pages.
 * [device] is lib/device.js's e2ee().
 */
export async function handlePayload(ext, device, from, fromName, type, body, nowMs = Date.now()) {
  const out = { notes: [], clears: [], events: [] };
  switch (type) {
    case TYPE.TEST: {
      const text = decodeUtf8(body);
      if (text !== null) out.notes.push({ id: "test:" + from + ":" + nowMs, title: "Test message from " + fromName, message: text });
      break;
    }
    case TYPE.SMS:
      await onText(ext, device, from, fromName, decodeText(body), nowMs, out);
      break;
    case TYPE.SMS_SHARE:
      await onShare(ext, device, from, fromName, decodeNotice(body), out);
      break;
    case TYPE.SMS_ANSWER: {
      const answer = decodeAnswer(body);
      if (!answer) break;
      await device.update((s) => {
        if (answer.outcome === "NOT_ALLOWED") delete s.sharing[from];
        else if (answer.outcome === "OK") {
          const known = s.sharing[from] ?? { sims: [], defaultSim: null };
          s.sharing[from] = answer.sims ? { sims: answer.sims, defaultSim: answer.defaultSim } : known;
        }
      });
      out.events.push({ type: "answer", phone: from, answer });
      break;
    }
    case TYPE.SMS_STATUS: {
      const status = decodeStatus(body);
      if (!status) break;
      out.events.push({ type: "status", phone: from, status });
      const why = statusMessage(status.outcome);
      if (why) out.notes.push(failedText(from, status.command, status.to, why));
      break;
    }
    case TYPE.MIRROR:
      await onBatch(ext, device, from, fromName, decodeBatch(body), nowMs, out);
      break;
    case TYPE.RESULT: {
      const result = decodeResult(body);
      if (!result) break;
      out.events.push({ type: "result", phone: from, result });
      const why = resultMessage(result.outcome);
      if (why) out.notes.push({ id: "result:" + result.command, title: "Not done on " + fromName, message: why });
      break;
    }
  }
  return out;
}

function failedText(phone, command, to, why) {
  return {
    id: "status:" + command,
    title: "Your text to " + to + " was not sent",
    message: why,
    click: { open: textsUrl(phone, to) },
  };
}

async function onText(ext, device, from, fromName, text, nowMs, out) {
  if (!text) return;
  // A text proves the phone shares them, even if its notice was lost.
  await device.update((s) => {
    s.sharing[from] ??= { sims: [], defaultSim: null };
  });
  const texts = (await session(ext, SESSION.TEXTS, [])).filter(
    (t) => t.at > nowMs - RECENT_MS && !(t.phone === from && t.id === text.id),
  );
  texts.unshift({ ...text, phone: from, phoneName: fromName });
  texts.sort((a, b) => b.at - a.at);
  await ext.storage.session.set({ [SESSION.TEXTS]: texts.slice(0, MAX_TEXTS) });

  const code = findCode(text.text);
  const open = { open: textsUrl(from, text.address) };
  const buttons = [];
  if (code) buttons.push({ title: "Copy code", act: { copy: code } });
  buttons.push({ title: "Reply", act: open });
  out.notes.push({
    id: "sms:" + from + ":" + text.id,
    title: (text.name || text.address) + (code ? " · code " + code : ""),
    message: text.text,
    context: "Text on " + fromName + (text.simName ? ", " + text.simName : ""),
    click: open,
    // Without buttons (Firefox), a click copies the code: that is what a code is for.
    clickWithoutButtons: code ? { copy: code } : open,
    buttons,
  });
  out.events.push({ type: "text", phone: from });
}

async function onShare(ext, device, from, fromName, notice, out) {
  if (!notice) return;
  const wasSharing = await device.update((s) => {
    const was = from in s.sharing;
    if (notice.on) s.sharing[from] = { sims: notice.sims, defaultSim: notice.defaultSim };
    else delete s.sharing[from];
    return was;
  });
  if (!notice.on) {
    const texts = (await session(ext, SESSION.TEXTS, [])).filter((t) => t.phone !== from);
    await ext.storage.session.set({ [SESSION.TEXTS]: texts });
  } else if (!wasSharing) {
    out.notes.push({
      id: "share:" + from,
      title: fromName + " shares its texts with this browser",
      message: "New texts show here. To read and send texts, click the Selfpush button and choose Texts.",
      click: { open: textsUrl(from) },
    });
  }
  out.events.push({ type: "sharing", phone: from });
}

async function onBatch(ext, device, from, fromName, batch, nowMs, out) {
  if (!batch) return;
  const show = await device.update((s) => {
    if (!s.mirror.show) return null;
    const applied = applyBatch(s.mirror.received[from], batch, Math.floor(nowMs / 1000));
    s.mirror.received[from] = applied.known;
    return applied;
  });
  if (!show) return;
  const mirrored = await session(ext, SESSION.MIRRORED, {});
  const items = mirrored[from] ?? {};
  for (const id of show.hide) {
    delete items[id];
    out.clears.push(mirrorNoteId(from, id));
  }
  for (const item of show.show) {
    items[item.id] = { ...item, phone: from, phoneName: fromName };
    out.notes.push(mirrorNote(from, fromName, item));
  }
  if (Object.keys(items).length) mirrored[from] = items;
  else delete mirrored[from];
  await ext.storage.session.set({ [SESSION.MIRRORED]: mirrored });
  out.events.push({ type: "mirrored", phone: from });
}

export const mirrorNoteId = (phone, item) => "mirror:" + phone + ":" + item;

function mirrorNote(phone, phoneName, item) {
  const open = { open: mirrorUrl(phone, item.id) };
  const buttons = item.actions
    .filter((a) => !a.input)
    .map((a) => ({ title: a.title, act: { action: { phone, item: item.id, action: a.index, title: a.title } } }));
  if (item.dismiss) buttons.push({ title: "Dismiss", act: { action: { phone, item: item.id, action: null } } });
  return {
    id: mirrorNoteId(phone, item.id),
    title: item.title || item.app,
    message: item.text ?? "",
    context: item.app + " on " + phoneName,
    click: open,
    clickWithoutButtons: open,
    buttons: buttons.slice(0, 2),
  };
}

/** A device that vouching made trusted: tells the user. */
export const joinedNote = (name, by) => ({
  id: "joined:" + name,
  title: name + " is now paired with this browser",
  message: by + " vouched for it.",
});

/**
 * A queued message that was dropped before it reached [item.to]. Returns
 * { notes, events } like handlePayload, so open pages stop waiting.
 */
export function droppedPayload(item, code, names = () => "your phone") {
  const out = { notes: [], clears: [], events: [] };
  let body = null;
  try {
    body = JSON.parse(item.body);
  } catch {
    return out;
  }
  if (item.type === TYPE.SMS_SEND) {
    const status = { command: body.id, to: body.to, outcome: code === "EXPIRED" ? "EXPIRED" : code };
    out.events.push({ type: "status", phone: item.to, status });
    out.notes.push(failedText(item.to, body.id, body.to, statusMessage(code === "EXPIRED" ? "EXPIRED" : code)));
  } else if (item.type === TYPE.SMS_QUERY) {
    out.events.push({ type: "answer", phone: item.to, answer: { query: body.id, outcome: code === "EXPIRED" ? "EXPIRED" : "NOT_PAIRED" } });
  } else if (item.type === TYPE.ACTION) {
    const result = { command: body.id, item: body.item, outcome: code };
    out.events.push({ type: "result", phone: item.to, result });
    out.notes.push({ id: "result:" + body.id, title: "Not done on " + names(item.to), message: resultMessage(code) });
  }
  return out;
}

/**
 * Handles a request from an extension page. Returns its answer, and whether
 * a message was queued, so the background sends it now.
 */
export async function pageRequest(ext, device, request, nowMs = Date.now()) {
  const textOf = (built) => new TextDecoder().decode(built.body);
  switch (request?.op) {
    case "sharing": {
      const s = await device.state();
      const names = new Map(s.pins.map((p) => [p.deviceId, p.name]));
      const phones = Object.entries(s.sharing)
        .filter(([id]) => names.has(id))
        .map(([id, record]) => ({ id, name: names.get(id), sims: record.sims ?? [], defaultSim: record.defaultSim ?? null }));
      return { answer: { phones, mirror: s.mirror.show } };
    }
    case "query": {
      const built = query({ thread: request.thread, before: request.before, search: request.search }, nowMs);
      await device.enqueue(request.phone, TYPE.SMS_QUERY, textOf(built), LIFETIME.SMS_QUERY);
      return { answer: { id: built.id }, queued: true };
    }
    case "send": {
      const built = sendCommand(request.address, request.text, request.sim, nowMs);
      await device.enqueue(request.phone, TYPE.SMS_SEND, textOf(built), LIFETIME.ACTION);
      return { answer: { id: built.id }, queued: true };
    }
    case "act": {
      const built = actionCommand(request.item, request.action, request.title, request.text, nowMs);
      await device.enqueue(request.phone, TYPE.ACTION, textOf(built), LIFETIME.ACTION);
      return { answer: { id: built.id }, queued: true };
    }
    case "mirror": {
      await device.update((s) => {
        s.mirror.show = request.on === true;
        if (!s.mirror.show) s.mirror.received = {};
      });
      const clears = [];
      if (request.on !== true) {
        const mirrored = await session(ext, SESSION.MIRRORED, {});
        for (const [phone, items] of Object.entries(mirrored)) {
          for (const id of Object.keys(items)) clears.push(mirrorNoteId(phone, id));
        }
        await ext.storage.session.remove(SESSION.MIRRORED);
      }
      return { answer: { mirror: request.on === true }, clears };
    }
    case "sync":
      return { answer: {}, queued: true };
  }
  return { answer: { error: "Unknown request." } };
}
