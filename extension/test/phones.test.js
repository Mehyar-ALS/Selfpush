import assert from "node:assert/strict";
import { test } from "node:test";
import { SESSION, droppedPayload, handlePayload, pageRequest } from "../lib/phones.js";

const json = (value) => new TextEncoder().encode(JSON.stringify(value));

function fakes({ show = false } = {}) {
  const store = {};
  const ext = {
    storage: {
      session: {
        async get(key) {
          return key in store ? { [key]: structuredClone(store[key]) } : {};
        },
        async set(items) {
          Object.assign(store, structuredClone(items));
        },
        async remove(key) {
          delete store[key];
        },
      },
    },
  };
  const state = {
    pins: [{ deviceId: "p1", name: "Pixel" }],
    sharing: {},
    mirror: { show, received: {} },
  };
  const queued = [];
  const device = {
    async state() {
      return structuredClone(state);
    },
    async update(fn) {
      return fn(state);
    },
    async enqueue(to, type, body, lifetime) {
      queued.push({ to, type, body: JSON.parse(body), lifetime });
    },
  };
  return { ext, store, state, queued, device };
}

test("a text is kept for this session and its code gets a Copy button", async () => {
  const f = fakes();
  const out = await handlePayload(f.ext, f.device, "p1", "Pixel", "sms",
    json({ v: 1, id: "m1", address: "+491761234", text: "Your code is 482913.", at: 1000 }), 2000);
  assert.equal(f.store[SESSION.TEXTS].length, 1);
  assert.equal(f.store[SESSION.TEXTS][0].phoneName, "Pixel");
  assert.ok("p1" in f.state.sharing, "a text proves the phone shares them");
  const [note] = out.notes;
  assert.deepEqual(note.buttons[0], { title: "Copy code", act: { copy: "482913" } });
  assert.deepEqual(note.clickWithoutButtons, { copy: "482913" });
  assert.deepEqual(out.events, [{ type: "text", phone: "p1" }]);
});

test("when a phone stops sharing, its texts go too", async () => {
  const f = fakes();
  let out = await handlePayload(f.ext, f.device, "p1", "Pixel", "sms-share",
    json({ on: true, sims: [{ id: 1, name: "Work" }], defaultSim: 1 }));
  assert.equal(out.notes.length, 1);
  assert.deepEqual(f.state.sharing.p1, { sims: [{ id: 1, name: "Work" }], defaultSim: 1 });
  await handlePayload(f.ext, f.device, "p1", "Pixel", "sms", json({ v: 1, id: "m1", address: "+1", text: "hi", at: 5 }), 10);

  out = await handlePayload(f.ext, f.device, "p1", "Pixel", "sms-share", json({ on: false }));
  assert.equal("p1" in f.state.sharing, false);
  assert.deepEqual(f.store[SESSION.TEXTS], []);
  assert.deepEqual(out.events, [{ type: "sharing", phone: "p1" }]);
});

test("an answer updates the SIMs, and NOT_ALLOWED stops sharing", async () => {
  const f = fakes();
  f.state.sharing.p1 = { sims: [], defaultSim: null };
  let out = await handlePayload(f.ext, f.device, "p1", "Pixel", "sms-answer",
    json({ query: "q1", outcome: "OK", sims: [{ id: 2, name: "Home" }], defaultSim: 2 }));
  assert.deepEqual(f.state.sharing.p1.sims, [{ id: 2, name: "Home" }]);
  assert.equal(out.events[0].answer.query, "q1");

  out = await handlePayload(f.ext, f.device, "p1", "Pixel", "sms-answer", json({ query: "q2", outcome: "NOT_ALLOWED" }));
  assert.equal("p1" in f.state.sharing, false);
});

test("a failed text shows a note; a sent one does not", async () => {
  const f = fakes();
  let out = await handlePayload(f.ext, f.device, "p1", "Pixel", "sms-status", json({ command: "c1", to: "+1", outcome: "SENT" }));
  assert.equal(out.notes.length, 0);
  out = await handlePayload(f.ext, f.device, "p1", "Pixel", "sms-status", json({ command: "c2", to: "+1", outcome: "FAILED" }));
  assert.equal(out.notes[0].message, "The phone could not send it.");
  assert.equal(out.events[0].status.outcome, "FAILED");
});

test("mirrored notifications show only when the user turned them on", async () => {
  const batch = json({ seq: 1, upserts: [{ id: "n1", pkg: "p", app: "Chat", title: "Ann", text: "Hi", postedAt: 1, dismiss: true }] });
  const off = fakes();
  let out = await handlePayload(off.ext, off.device, "p1", "Pixel", "notifications", batch);
  assert.equal(out.notes.length, 0);
  assert.equal(off.store[SESSION.MIRRORED], undefined);

  const on = fakes({ show: true });
  out = await handlePayload(on.ext, on.device, "p1", "Pixel", "notifications", batch);
  assert.equal(on.store[SESSION.MIRRORED].p1.n1.phoneName, "Pixel");
  assert.equal(out.notes[0].buttons.at(-1).title, "Dismiss");

  out = await handlePayload(on.ext, on.device, "p1", "Pixel", "notifications", json({ seq: 2, removes: ["n1"] }));
  assert.deepEqual(out.clears, ["mirror:p1:n1"]);
  assert.equal(on.store[SESSION.MIRRORED].p1, undefined);
});

test("page requests list sharing phones and queue commands", async () => {
  const f = fakes();
  f.state.sharing = { p1: { sims: [], defaultSim: null }, gone: { sims: [] } };
  let r = await pageRequest(f.ext, f.device, { op: "sharing" });
  assert.deepEqual(r.answer.phones.map((p) => p.name), ["Pixel"]);

  r = await pageRequest(f.ext, f.device, { to: "background", op: "send", phone: "p1", address: "+1", text: "hi", sim: null }, 5);
  assert.equal(r.queued, true);
  assert.equal(f.queued[0].type, "sms-send");
  assert.equal(f.queued[0].body.id, r.answer.id);
  assert.equal(f.queued[0].body.to, "+1");

  r = await pageRequest(f.ext, f.device, { op: "sync" });
  assert.equal(r.queued, true);
  r = await pageRequest(f.ext, f.device, { op: "nope" });
  assert.ok(r.answer.error);
});

test("turning mirroring off clears what is shown", async () => {
  const f = fakes({ show: true });
  f.store[SESSION.MIRRORED] = { p1: { n1: {}, n2: {} } };
  const r = await pageRequest(f.ext, f.device, { op: "mirror", on: false });
  assert.equal(f.state.mirror.show, false);
  assert.deepEqual(r.clears, ["mirror:p1:n1", "mirror:p1:n2"]);
  assert.equal(f.store[SESSION.MIRRORED], undefined);
});

test("a dropped text tells the page and the user", () => {
  const out = droppedPayload({ to: "p1", type: "sms-send", body: JSON.stringify({ id: "c1", to: "+1" }) }, "EXPIRED");
  assert.equal(out.events[0].status.outcome, "EXPIRED");
  assert.match(out.notes[0].message, /too late/);
  const asked = droppedPayload({ to: "p1", type: "sms-query", body: JSON.stringify({ id: "q1" }) }, "NOT_PAIRED");
  assert.deepEqual(asked.events[0].answer, { query: "q1", outcome: "NOT_PAIRED" });
  assert.deepEqual(droppedPayload({ to: "p1", type: "sms-send", body: "{" }, "EXPIRED").events, []);
});
