import assert from "node:assert/strict";
import { test } from "node:test";
import { applyBatch, decodeAnswer, decodeBatch, decodeText, findCode, samePhoneNumber, sendCommand } from "../lib/payloads.js";

const json = (value) => new TextEncoder().encode(JSON.stringify(value));

test("one-time codes are found, but not numbers, dates or amounts", () => {
  assert.equal(findCode("Your code is 482913."), "482913");
  assert.equal(findCode("Code: 123-456"), "123456");
  assert.equal(findCode("5521 is your code"), "5521");
  assert.equal(findCode("Call +4917612345678"), null);
  assert.equal(findCode("Due 12/2025"), null);
  assert.equal(findCode("Paid 1234.50 EUR"), null);
  assert.equal(findCode("Hello"), null);
});

test("phone numbers match by their last nine digits", () => {
  assert.ok(samePhoneNumber("+49 176 12345678", "017612345678"));
  assert.ok(samePhoneNumber("Bank", "BANK"));
  assert.ok(!samePhoneNumber("12345", "12345 "));
  assert.ok(!samePhoneNumber("Info 12345678", "12345678"));
  assert.ok(!samePhoneNumber("+49 176 12345678", "+49 176 12345679"));
});

test("payloads decode with defaults and reject the wrong shape", () => {
  assert.equal(decodeText(json({ v: 1, id: "a", address: "+1", text: "hi", at: 5 })).text, "hi");
  assert.equal(decodeText(json({ v: 2, id: "a", address: "+1", text: "hi", at: 5 })), null);
  assert.equal(decodeText(json({ id: "a", text: "hi" })), null);
  const answer = decodeAnswer(json({ query: "q", outcome: "OK", conversations: [{ thread: 1 }] }));
  assert.equal(answer.more, false);
  assert.equal(answer.sims, null);
  assert.equal(answer.conversations.length, 1);
});

test("a send command omits a missing SIM and clips long text", () => {
  const command = JSON.parse(new TextDecoder().decode(sendCommand("+1", "x".repeat(3000), null, 7).body));
  assert.equal(command.text.length, 2000);
  assert.equal("sim" in command, false);
  assert.equal(command.sentAt, 7);
});

test("mirror batches apply in order; late or repeated ones change nothing", () => {
  const item = (id) => ({ id, pkg: "p", app: "App", postedAt: 1 });
  const batch = (value) => decodeBatch(json(value));

  let r = applyBatch({}, batch({ seq: 2, upserts: [item("a"), item("b")] }), 100);
  assert.deepEqual(r.show.map((i) => i.id), ["a", "b"]);
  r = applyBatch(r.known, batch({ seq: 1, removes: ["a"] }), 100);
  assert.deepEqual(r.hide, []);
  r = applyBatch(r.known, batch({ seq: 3, snapshot: true, upserts: [item("b")] }), 100);
  assert.deepEqual(r.hide, ["a"]);
  assert.deepEqual(r.show.map((i) => i.id), ["b"]);
  r = applyBatch(r.known, batch({ seq: 3, upserts: [item("a")] }), 100);
  assert.deepEqual(r.show, []);
  r = applyBatch(r.known, batch({ seq: 4, removes: ["b"] }), 100);
  assert.deepEqual(r.hide, ["b"]);
});

test("old items are forgotten after a day and two hours", () => {
  const known = { a: { seq: 9, live: false, at: 0 } };
  const r = applyBatch(known, { seq: 1, snapshot: false, upserts: [{ id: "a" }], removes: [] }, 26 * 3600 + 1);
  assert.deepEqual(r.show.map((i) => i.id), ["a"]);
});
