// Receiving: finds the pushes sent to this browser and turns them into
// notifications. Nothing here touches browser APIs directly, so it runs under
// Node's test runner too.

import { clip, isWebAddress } from "./push.js";

// connection.js clears these two when the connection changes.
const CURSOR = "cursor";
const SEEN = "seen";
const PREFS = "receive";
/** How many handled push IDs are remembered, so a push is never shown twice. */
const SEEN_LIMIT = 200;
/** How far back a catch-up looks after the event cursor expired. */
const CATCH_UP = 50;

/** { openLinks }: links sent to this browser open in a new tab unless turned off. */
export async function receivePrefs(ext) {
  const stored = (await ext.storage.local.get(PREFS))[PREFS] ?? {};
  return { openLinks: stored.openLinks !== false };
}

export async function saveReceivePrefs(ext, prefs) {
  await ext.storage.local.set({ [PREFS]: prefs });
}

/** True when [push] was sent to device [deviceId] by another device or the website. */
export function isForDevice(push, deviceId) {
  if (!push || push.sender?.device_id === deviceId) return false;
  return (push.recipients ?? []).some((r) => r.device_id === deviceId);
}

/** The new pushes for [deviceId] in a page of events, oldest first. */
export function incoming(events, deviceId) {
  return events.filter((e) => e.type === "push.created" && isForDevice(e.push, deviceId)).map((e) => e.push);
}

/**
 * Reads what changed since the stored cursor and hands each new push for this
 * browser to [deliver], oldest first. The first run only records where to
 * start: pushes from before the connection are not shown. [api] is a client
 * from api.js. Returns the pushes delivered.
 */
export async function sync(ext, api, deviceId, deliver) {
  const stored = await ext.storage.local.get([CURSOR, SEEN]);
  let cursor = stored[CURSOR];
  const seen = stored[SEEN] ?? [];
  if (cursor === undefined) {
    const { cursor: start } = await api.pushes(1);
    await ext.storage.local.set({ [CURSOR]: start });
    return [];
  }
  const delivered = [];
  const take = async (pushes) => {
    for (const push of pushes) {
      if (seen.includes(push.id)) continue;
      seen.push(push.id);
      // Reading it marks it delivered for the sender; a push deleted meanwhile is skipped.
      const fresh = await api.push(push.id).catch((error) => {
        if (error.status === 404) return null;
        throw error;
      });
      if (fresh) {
        await deliver(fresh);
        delivered.push(fresh);
      }
    }
  };
  for (;;) {
    let page;
    try {
      page = await api.events(cursor);
    } catch (error) {
      if (error.code !== "CURSOR_EXPIRED") throw error;
      // Offline too long: start again from now, showing what still waits for this browser.
      const snapshot = await api.pushes(CATCH_UP);
      const waiting = snapshot.pushes
        .filter((p) => isForDevice(p, deviceId))
        .filter((p) => !p.recipients.find((r) => r.device_id === deviceId).fetched_at)
        .reverse();
      await take(waiting);
      await save(ext, snapshot.cursor, seen);
      return delivered;
    }
    await take(incoming(page.events ?? [], deviceId));
    cursor = page.cursor;
    await save(ext, cursor, seen);
    if (!page.has_more) return delivered;
  }
}

async function save(ext, cursor, seen) {
  await ext.storage.local.set({ [CURSOR]: cursor, [SEEN]: seen.slice(-SEEN_LIMIT) });
}

/** Who sent [push], as the notification names them. */
export function senderName(push) {
  const s = push.sender ?? {};
  if (s.kind === "web") return "the website";
  return s.device_name || s.name || "Selfpush";
}

/**
 * The notification for [push]: { title, message, url }. [url] is what a click
 * opens: the link itself, or the inbox for notes and files.
 */
export function notificationFor(push, server) {
  const from = "From " + senderName(push);
  const inbox = server + "/inbox";
  switch (push.type) {
    case "link": {
      let host = push.url;
      try {
        host = new URL(push.url).host;
      } catch {}
      const lines = [push.body, push.url, from].filter(Boolean);
      return { title: clip(push.title || host, 120), message: clip(lines.join("\n"), 400), url: isWebAddress(push.url) ? push.url : inbox };
    }
    case "file":
      return {
        title: clip(push.title || push.file?.name || "File", 120),
        message: clip([push.title ? push.file?.name : "", push.body, from].filter(Boolean).join("\n"), 400),
        url: inbox,
      };
    default:
      return {
        title: clip(push.title || "Note", 120),
        message: clip([push.body, from].filter(Boolean).join("\n"), 400),
        url: inbox,
      };
  }
}

/**
 * Reads a server-sent event stream as text chunks arrive and calls
 * [onEvent] with each event's name ("message" when it has none). Comments,
 * such as the server's pings, are skipped. Returns the function to feed chunks to.
 */
export function eventStreamParser(onEvent) {
  let buffer = "";
  return (chunk) => {
    buffer += chunk.replace(/\r\n?/g, "\n");
    let end;
    while ((end = buffer.indexOf("\n\n")) !== -1) {
      const block = buffer.slice(0, end);
      buffer = buffer.slice(end + 2);
      let name = "message";
      let isEvent = false;
      for (const line of block.split("\n")) {
        if (!line || line.startsWith(":")) continue;
        isEvent = true;
        if (line.startsWith("event:")) name = line.slice(6).trim();
      }
      if (isEvent) onEvent(name);
    }
  };
}
