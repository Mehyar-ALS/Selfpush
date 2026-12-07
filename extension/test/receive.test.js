import assert from "node:assert/strict";
import { test } from "node:test";
import { ApiError } from "../lib/api.js";
import { eventStreamParser, incoming, notificationFor, receivePrefs, saveReceivePrefs, sync } from "../lib/receive.js";

function fakeExt() {
  const data = {};
  return {
    data,
    storage: {
      local: {
        get: async (keys) => Object.fromEntries([keys].flat().filter((k) => k in data).map((k) => [k, structuredClone(data[k])])),
        set: async (values) => Object.assign(data, structuredClone(values)),
        remove: async (keys) => [keys].flat().forEach((k) => delete data[k]),
      },
    },
  };
}

const ME = "dev-firefox";
const push = (id, extra = {}) => ({
  id,
  type: "link",
  title: "",
  body: "",
  url: "https://example.com/" + id,
  sender: { kind: "device", device_id: "dev-pixel", device_name: "Pixel" },
  recipients: [{ device_id: ME, fetched_at: null }],
  ...extra,
});

/** An API that serves [pages] of events in turn and records what was fetched. */
function fakeApi(pages, { start = 7, snapshot } = {}) {
  const fetched = [];
  const cursors = [];
  return {
    fetched,
    cursors,
    pushes: async () => snapshot ?? { pushes: [], cursor: start, has_more: false },
    events: async (cursor) => {
      cursors.push(cursor);
      const page = pages.shift();
      if (page instanceof Error) throw page;
      return page;
    },
    push: async (id) => {
      fetched.push(id);
      return push(id);
    },
  };
}

test("only new pushes from other devices addressed to this one count", () => {
  const events = [
    { type: "push.created", push: push("a") },
    { type: "push.updated", push: push("a") },
    { type: "push.created", push: push("mine", { sender: { kind: "device", device_id: ME } }) },
    { type: "push.created", push: push("other", { recipients: [{ device_id: "dev-laptop" }] }) },
    { type: "push.deleted", push: push("b") },
  ];
  assert.deepEqual(incoming(events, ME).map((p) => p.id), ["a"]);
});

test("the first sync only records where to start", async () => {
  const ext = fakeExt();
  const api = fakeApi([]);
  const shown = [];
  assert.deepEqual(await sync(ext, api, ME, (p) => shown.push(p)), []);
  assert.equal(ext.data.cursor, 7);
  assert.equal(api.cursors.length, 0);
});

test("a sync shows each new push once, fetching it so it counts as delivered", async () => {
  const ext = fakeExt();
  ext.data.cursor = 7;
  const api = fakeApi([
    { events: [{ type: "push.created", push: push("a") }], cursor: 8, has_more: true },
    { events: [{ type: "push.created", push: push("b") }, { type: "push.created", push: push("a") }], cursor: 10, has_more: false },
  ]);
  const shown = [];
  await sync(ext, api, ME, (p) => shown.push(p.id));
  assert.deepEqual(shown, ["a", "b"]);
  assert.deepEqual(api.fetched, ["a", "b"]);
  assert.deepEqual(api.cursors, [7, 8]);
  assert.equal(ext.data.cursor, 10);

  // The same events again, as after a lost save: nothing is shown twice.
  ext.data.cursor = 7;
  const again = fakeApi([{ events: [{ type: "push.created", push: push("a") }], cursor: 10, has_more: false }]);
  await sync(ext, again, ME, (p) => shown.push(p.id));
  assert.deepEqual(shown, ["a", "b"]);
});

test("a push deleted before it was read is skipped", async () => {
  const ext = fakeExt();
  ext.data.cursor = 1;
  const api = fakeApi([{ events: [{ type: "push.created", push: push("gone") }], cursor: 2, has_more: false }]);
  api.push = async () => {
    throw new ApiError(404, "NOT_FOUND", "Push not found");
  };
  const shown = [];
  await sync(ext, api, ME, (p) => shown.push(p.id));
  assert.deepEqual(shown, []);
  assert.equal(ext.data.cursor, 2);
});

test("an expired cursor starts over, showing only what still waits for this browser", async () => {
  const ext = fakeExt();
  ext.data.cursor = 1;
  const snapshot = {
    pushes: [
      push("new"),
      push("read", { recipients: [{ device_id: ME, fetched_at: "2026-12-07T10:00:00Z" }] }),
      push("older"),
    ],
    cursor: 50,
    has_more: true,
  };
  const api = fakeApi([new ApiError(410, "CURSOR_EXPIRED", "expired")], { snapshot });
  const shown = [];
  await sync(ext, api, ME, (p) => shown.push(p.id));
  assert.deepEqual(shown, ["older", "new"]);
  assert.equal(ext.data.cursor, 50);
});

test("other errors leave the cursor where it was", async () => {
  const ext = fakeExt();
  ext.data.cursor = 3;
  const api = fakeApi([new ApiError(0, "NETWORK", "offline")]);
  await assert.rejects(sync(ext, api, ME, () => {}), { code: "NETWORK" });
  assert.equal(ext.data.cursor, 3);
});

test("notifications name the sender and open the link or the inbox", () => {
  const link = notificationFor(push("a", { body: "look" }), "https://push.example.com");
  assert.deepEqual(link, { title: "example.com", message: "look\nhttps://example.com/a\nFrom Pixel", url: "https://example.com/a" });
  const note = notificationFor(push("n", { type: "note", title: "Hi", body: "text", url: undefined }), "https://push.example.com");
  assert.deepEqual(note, { title: "Hi", message: "text\nFrom Pixel", url: "https://push.example.com/inbox" });
  const file = notificationFor(
    push("f", { type: "file", url: undefined, file: { name: "a.pdf" }, sender: { kind: "web" } }),
    "https://push.example.com",
  );
  assert.deepEqual(file, { title: "a.pdf", message: "From the website", url: "https://push.example.com/inbox" });
  const odd = notificationFor(push("x", { url: "javascript:alert(1)" }), "https://push.example.com");
  assert.equal(odd.url, "https://push.example.com/inbox");
});

test("the stream parser reports named events and skips comments", () => {
  const names = [];
  const feed = eventStreamParser((name) => names.push(name));
  feed("retry: 5000\n: connected\n\n: ping\n\nevent: chan");
  feed("ged\r\ndata: {}\r\n\r\nevent: changed\ndata: {}\n");
  assert.deepEqual(names, ["message", "changed"]);
  feed("\n");
  assert.deepEqual(names, ["message", "changed", "changed"]);
});

test("links open in a new tab unless turned off", async () => {
  const ext = fakeExt();
  assert.equal((await receivePrefs(ext)).openLinks, true);
  await saveReceivePrefs(ext, { openLinks: false });
  assert.equal((await receivePrefs(ext)).openLinks, false);
});
