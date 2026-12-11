import assert from "node:assert/strict";
import { test } from "node:test";
import { ApiError, client } from "../lib/api.js";
import { sendFiles } from "../lib/upload.js";

/** A fake server API that records each call. [fail] can throw for a call. */
function fakeApi(fail = () => {}) {
  const calls = [];
  let next = 0;
  const record = (name, ...args) => {
    calls.push([name, ...args]);
    fail(name, calls.filter((c) => c[0] === name).length);
  };
  return {
    calls,
    reserveUpload: async (...args) => (record("reserve", ...args), { id: "u" + ++next }),
    uploadContent: async (id, bytes) => record("content", id, new TextDecoder().decode(bytes)),
    completeUpload: async (...args) => record("complete", ...args),
    send: async (...args) => record("send", ...args),
  };
}

const file = (name, text, type = "text/plain") => new File([text], name, { type });

test("each file is reserved, sent, confirmed and pushed; the note goes with the first", async () => {
  const api = fakeApi();
  const progress = [];
  await sendFiles(api, [file("a.txt", "abc"), file("b.bin", "xy", "")], { title: "T", note: "N", target: "d1" }, (p) => progress.push(p));

  assert.deepEqual(api.calls.map((c) => c[0]), ["reserve", "content", "complete", "send", "reserve", "content", "complete", "send"]);
  assert.deepEqual(api.calls[0], ["reserve", "a.txt", "text/plain", 3]);
  assert.deepEqual(api.calls[4], ["reserve", "b.bin", "application/octet-stream", 2]);
  assert.deepEqual(api.calls[1], ["content", "u1", "abc"]);
  // SHA-256("abc")
  assert.equal(api.calls[2][2], "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  assert.deepEqual(api.calls[3][1], { type: "file", upload_id: "u1", title: "T", body: "N", device_ids: ["d1"] });
  assert.deepEqual(api.calls[7][1], { type: "file", upload_id: "u2", title: "", body: "", device_ids: ["d1"] });
  assert.deepEqual(progress.map((p) => [p.index, p.sentBytes, p.totalBytes]), [[0, 0, 5], [1, 3, 5], [2, 5, 5]]);
});

test("too many requests at once waits and retries the push with the same key", async () => {
  const api = fakeApi((name, n) => {
    if (name === "send" && n < 3) throw new ApiError(429, "RATE_LIMITED", "slow down");
  });
  const waits = [];
  await sendFiles(api, [file("a.txt", "a")], {}, undefined, async (ms) => waits.push(ms));
  const sends = api.calls.filter((c) => c[0] === "send");
  assert.equal(sends.length, 3);
  assert.equal(new Set(sends.map((s) => s[2])).size, 1);
  assert.equal(waits.length, 2);
  assert.deepEqual(sends[0][1], { type: "file", upload_id: "u1", title: "", body: "", all_devices: true });
});

test("a failure names the file and stops; the files before it are sent", async () => {
  const api = fakeApi((name, n) => {
    if (name === "reserve" && n === 2) throw new ApiError(413, "FILE_TOO_LARGE", "Files can be at most 100 MiB");
  });
  await assert.rejects(sendFiles(api, [file("a", "1"), file("big", "2"), file("c", "3")], {}, undefined, async () => {}), (error) => {
    assert.equal(error.file, "big");
    assert.equal(error.code, "FILE_TOO_LARGE");
    return true;
  });
  assert.equal(api.calls.filter((c) => c[0] === "send").length, 1);
  assert.equal(api.calls.filter((c) => c[0] === "reserve").length, 2);
});

test("file content goes to the server as raw bytes", async () => {
  const seen = [];
  const fetchImpl = async (url, init) => {
    seen.push({ url, init });
    return new Response("{}", { status: 200 });
  };
  await client("https://push.example", "tok", fetchImpl).uploadContent("u 1", new TextEncoder().encode("hi").buffer);
  assert.equal(seen[0].url, "https://push.example/api/v1/uploads/u%201/content");
  assert.equal(seen[0].init.method, "PUT");
  assert.equal(seen[0].init.headers["Content-Type"], "application/octet-stream");
  assert.ok(seen[0].init.body instanceof ArrayBuffer);
});
