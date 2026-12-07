// This browser's connection to a Selfpush server, kept in extension storage.
// [ext] is the WebExtension `browser` object, passed in so tests can fake it.

import { ApiError, client } from "./api.js";

const KEY = "connection";
const TARGET = "target";
/** What lib/receive.js keeps: where it is in the event feed and what it showed. */
const RECEIVING = ["cursor", "seen"];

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

/** Forgets the credential and the site access that came with it. */
export async function forget(ext, server) {
  await ext.storage.local.remove([KEY, TARGET, ...RECEIVING]);
  if (server) await ext.permissions.remove({ origins: [server + "/*"] }).catch(() => {});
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
