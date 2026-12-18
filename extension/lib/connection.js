// This browser's connection to a Selfpush server, kept in extension storage.
// [ext] is the WebExtension `browser` object, passed in so tests can fake it.

import { ApiError, client } from "./api.js";
import { indexedDbKeystore } from "./e2ee/keystore.js";

const KEY = "connection";
const TARGET = "target";
/** The To menu's devices as the server last listed them, so the menu opens filled. */
export const TARGET_DEVICES = "targetDevices";
/** What lib/receive.js keeps: where it is in the event feed and what it showed. */
const RECEIVING = ["cursor", "seen"];
/** What lib/device.js keeps: paired devices, queued envelopes and shared phones. */
const ENCRYPTION = "e2ee";
/** Whether the server keeps push titles, as it last said. */
const TITLES = "pushTitles";

/** { server, token, deviceId, deviceName, username }, or null when not connected. */
export async function connection(ext) {
  const stored = await ext.storage.local.get(KEY);
  const c = stored[KEY];
  return c && c.server && c.token ? c : null;
}

/** Stores a new connection. Receiving starts afresh: older pushes are not shown. */
export async function saveConnection(ext, value) {
  await ext.storage.local.remove(RECEIVING);
  await ext.storage.local.set({ [KEY]: value });
}

/**
 * Forgets the credential, the site access that came with it, and this
 * browser's encryption keys and pairings: the server drops the device's keys
 * with it, so they can't be used again.
 */
export async function forget(ext, server) {
  await ext.storage.local.remove([KEY, TARGET, TARGET_DEVICES, ENCRYPTION, TITLES, ...RECEIVING]);
  if (typeof indexedDB !== "undefined") await indexedDbKeystore.clear().catch(() => {});
  if (ext.storage.session) await ext.storage.session.remove(["texts", "mirrored", "alerts"]).catch(() => {});
  if (server) await ext.permissions.remove({ origins: [server + "/*"] }).catch(() => {});
}

/**
 * Whether to ask for a push title. Returns the server's last answer at once
 * (yes when it never said), then asks the server again and calls [changed]
 * with the new answer if it differs. The server drops titles when they are off.
 */
export async function pushTitles(ext, changed = () => {}, fetchImpl) {
  const c = await connection(ext);
  const last = (await ext.storage.local.get(TITLES))[TITLES] !== false;
  if (c) {
    client(c.server, c.token, fetchImpl).me().then(async (me) => {
      const on = me?.push_titles !== false;
      await ext.storage.local.set({ [TITLES]: on });
      if (on !== last) changed(on);
    }).catch(() => {});
  }
  return last;
}

/** The device the popup sent to last: "all" or a device ID. */
export async function lastTarget(ext) {
  return (await ext.storage.local.get(TARGET))[TARGET] ?? "all";
}

export async function saveTarget(ext, target) {
  await ext.storage.local.set({ [TARGET]: target });
}

/**
 * Sends [push] with the stored credential. A credential the server no longer
 * accepts is forgotten, so the next attempt asks to connect again. Throws
 * ApiError; code NOT_CONNECTED when there is no connection.
 */
export async function sendPush(ext, push, fetchImpl) {
  const c = await connection(ext);
  if (!c) throw new ApiError(0, "NOT_CONNECTED", "This browser is not connected to Selfpush yet.");
  try {
    return await client(c.server, c.token, fetchImpl).send(push, crypto.randomUUID());
  } catch (error) {
    if (error instanceof ApiError && error.disconnected) await forget(ext, c.server);
    throw error;
  }
}
