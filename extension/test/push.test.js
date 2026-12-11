import assert from "node:assert/strict";
import { test } from "node:test";
import { clip, isWebAddress, linkPush, MAX_BODY, MAX_TITLE, notePush, selectionPush } from "../lib/push.js";

test("only web pages are links", () => {
  assert.ok(isWebAddress("https://example.com/a?b=1"));
  assert.ok(isWebAddress("http://example.com/"));
  for (const url of ["about:newtab", "file:///etc/passwd", "moz-extension://x/popup.html", "", "not a url"]) {
    assert.equal(isWebAddress(url), false, url);
  }
  assert.equal(isWebAddress("https://example.com/" + "a".repeat(2048)), false);
});

test("a note needs text and is clipped to the server limits", () => {
  assert.equal(notePush({ title: "T", note: "  " }, "all"), null);
  assert.deepEqual(notePush({ title: " T ", note: "hello" }, "d1"), { type: "note", title: "T", body: "hello", device_ids: ["d1"] });
  const long = notePush({ title: "x".repeat(MAX_TITLE + 5), note: "y".repeat(MAX_BODY + 5) }, "all");
  assert.equal(Array.from(long.title).length, MAX_TITLE);
  assert.equal(Array.from(long.body).length, MAX_BODY);
  assert.equal(long.all_devices, true);
});

test("a page becomes a link to every device, or to one", () => {
  assert.deepEqual(linkPush({ url: "https://example.com/", title: " Example ", note: "read this" }, "all"), {
    type: "link", url: "https://example.com/", title: "Example", body: "read this", all_devices: true,
  });
  assert.deepEqual(linkPush({ url: "https://example.com/", title: "", note: "" }, "dev-1").device_ids, ["dev-1"]);
  assert.equal(linkPush({ url: "about:blank", title: "x" }, "all"), null);
});

test("long titles and notes are cut to the server's limits", () => {
  const push = linkPush({ url: "https://example.com/", title: "t".repeat(500), note: "é".repeat(MAX_BODY + 5) }, "all");
  assert.equal(Array.from(push.title).length, MAX_TITLE);
  assert.equal(Array.from(push.body).length, MAX_BODY);
  assert.ok(push.body.endsWith("…"));
  assert.equal(clip("  short  ", 10), "short");
});

test("selected text keeps the page's address and fits the limit", () => {
  const push = selectionPush({ text: "a quote", pageTitle: "Article", pageUrl: "https://example.com/post" }, "all");
  assert.deepEqual(push, { type: "note", title: "Article", body: "a quote\n\nhttps://example.com/post", all_devices: true });
  const long = selectionPush({ text: "x".repeat(MAX_BODY * 2), pageTitle: "", pageUrl: "https://example.com/" }, "all");
  assert.equal(Array.from(long.body).length, MAX_BODY);
  assert.ok(long.body.endsWith("https://example.com/"));
  assert.equal(selectionPush({ text: "   ", pageTitle: "", pageUrl: "" }, "all"), null);
  assert.equal(selectionPush({ text: "hi", pageTitle: "", pageUrl: "about:blank" }, "all").body, "hi");
});
