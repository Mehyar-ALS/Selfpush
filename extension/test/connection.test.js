import assert from "node:assert/strict";
import { test } from "node:test";
import { connection, lastTarget, pushTitles, saveConnection, saveTarget, sendPush } from "../lib/connection.js";

/** The parts of the WebExtension API the connection uses. */
function fakeExt() {
  const data = {};
  const removed = [];
  return {
    removed,
    storage: {
      local: {
        get: async (key) => (key in data ? { [key]: structuredClone(data[key]) } : {}),
        set: async (values) => Object.assign(data, structuredClone(values)),
        remove: async (keys) => [keys].flat().forEach((k) => delete data[k]),
      },
    },
    permissions: { remove: async (p) => removed.push(...p.origins) },
  };
}

const stored = { server: "https://push.example.com", token: "tok", deviceId: "d1", deviceName: "Firefox", username: "mehyar" };

test("sending without a connection asks to connect", async () => {
  const error = await sendPush(fakeExt(), {}).catch((e) => e);
  assert.equal(error.code, "NOT_CONNECTED");
});

test("a send uses the stored server and a fresh idempotency key each time", async () => {
  const ext = fakeExt();
  await saveConnection(ext, stored);
  const keys = [];
  const fetch = async (url, init) => {
    assert.equal(url, "https://push.example.com/api/v1/pushes");
    keys.push(init.headers["Idempotency-Key"]);
    return new Response("{}", { status: 201 });
  };
  await sendPush(ext, { type: "note" }, fetch);
  await sendPush(ext, { type: "note" }, fetch);
  assert.equal(new Set(keys).size, 2);
});

test("a revoked credential is forgotten with its site access", async () => {
  const ext = fakeExt();
  await saveConnection(ext, stored);
  await saveTarget(ext, "d2");
  const fetch = async () => new Response(JSON.stringify({ error: { code: "DEVICE_REVOKED" } }), { status: 401 });
  const error = await sendPush(ext, { type: "note" }, fetch).catch((e) => e);
  assert.ok(error.disconnected);
  assert.equal(await connection(ext), null);
  assert.equal(await lastTarget(ext), "all");
  assert.deepEqual(ext.removed, ["https://push.example.com/*"]);
});

test("other failures keep the connection", async () => {
  const ext = fakeExt();
  await saveConnection(ext, stored);
  const fetch = async () => { throw new TypeError("offline"); };
  const error = await sendPush(ext, { type: "note" }, fetch).catch((e) => e);
  assert.equal(error.code, "NETWORK");
  assert.ok(await connection(ext));
});

test("push titles show until the server says they are off, then stay off", async () => {
  const ext = fakeExt();
  await saveConnection(ext, stored);
  const me = (on) => async (url) => {
    assert.equal(url, "https://push.example.com/api/v1/me");
    return new Response(JSON.stringify({ username: "mehyar", is_admin: false, push_titles: on }), { status: 200 });
  };
  const changed = Promise.withResolvers();
  assert.equal(await pushTitles(ext, changed.resolve, me(false)), true);
  assert.equal(await changed.promise, false);
  // The next page knows at once; a server that turns them back on is noticed.
  const again = Promise.withResolvers();
  assert.equal(await pushTitles(ext, again.resolve, me(true)), false);
  assert.equal(await again.promise, true);
});

test("push titles stay on when the server can't be asked", async () => {
  const ext = fakeExt();
  await saveConnection(ext, stored);
  let called = false;
  const on = await pushTitles(ext, () => { called = true; }, async () => { throw new Error("offline"); });
  await new Promise((r) => setTimeout(r, 0));
  assert.equal(on, true);
  assert.equal(called, false);
});
