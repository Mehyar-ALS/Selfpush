import assert from "node:assert/strict";
import { test } from "node:test";
import { ApiError, client, errorMessage, parseEnrollment, serverOrigin } from "../lib/api.js";

test("server addresses must be HTTPS, except on this computer", () => {
  assert.equal(serverOrigin("push.example.com"), "https://push.example.com");
  assert.equal(serverOrigin(" https://push.example.com/devices "), "https://push.example.com");
  assert.equal(serverOrigin("http://localhost:8080"), "http://localhost:8080");
  assert.equal(serverOrigin("http://127.0.0.1:8080/"), "http://127.0.0.1:8080");
  for (const bad of ["http://push.example.com", "https://user:pw@push.example.com", "", "ftp://x"]) {
    assert.equal(serverOrigin(bad), null, bad);
  }
});

test("the Devices page's app link carries the key and the server", () => {
  assert.deepEqual(parseEnrollment("selfpush://enroll?key=ABCD-EFGH&server=https%3A%2F%2Fpush.example.com"), {
    key: "ABCD-EFGH", server: "https://push.example.com",
  });
  assert.deepEqual(parseEnrollment("  ABCD-EFGH "), { key: "ABCD-EFGH", server: null });
});

/** A fake fetch that records requests and answers with [status] and [body]. */
function fakeFetch(status, body) {
  const calls = [];
  const fetch = async (url, init) => {
    calls.push({ url, ...init, json: init.body ? JSON.parse(init.body) : undefined });
    return new Response(body === undefined ? null : JSON.stringify(body), { status });
  };
  return { fetch, calls };
}

test("sending uses the device token, an idempotency key and no cookies", async () => {
  const { fetch, calls } = fakeFetch(201, { id: "p1" });
  const push = { type: "link", url: "https://example.com/", title: "", body: "", all_devices: true };
  await client("https://push.example.com", "tok", fetch).send(push, "key-1");
  const [call] = calls;
  assert.equal(call.url, "https://push.example.com/api/v1/pushes");
  assert.equal(call.method, "POST");
  assert.equal(call.headers.Authorization, "Bearer tok");
  assert.equal(call.headers["Idempotency-Key"], "key-1");
  assert.equal(call.credentials, "omit");
  assert.deepEqual(call.json, push);
});

test("the exchange sends no credential", async () => {
  const { fetch, calls } = fakeFetch(201, { token: "t", username: "u", device: { id: "d", name: "n" } });
  const result = await client("https://push.example.com", null, fetch).exchange("KEY", "Firefox on Linux");
  assert.equal(calls[0].headers.Authorization, undefined);
  assert.deepEqual(calls[0].json, { key: "KEY", name: "Firefox on Linux" });
  assert.equal(result.token, "t");
});

test("server errors keep their code; revoked devices count as disconnected", async () => {
  const { fetch } = fakeFetch(401, { error: { code: "DEVICE_REVOKED", message: "revoked" } });
  const error = await client("https://s", "t", fetch).devices().catch((e) => e);
  assert.ok(error instanceof ApiError);
  assert.equal(error.code, "DEVICE_REVOKED");
  assert.ok(error.disconnected);
  assert.match(errorMessage(error), /removed from your account/);
  const disabled = new ApiError(403, "ACCOUNT_DISABLED", "");
  assert.equal(disabled.disconnected, false);
  assert.match(errorMessage(new TypeError("fetch failed")), /Could not reach/);
});

test("a revoke answers 204 with no body", async () => {
  const { fetch, calls } = fakeFetch(204);
  await client("https://s", "t", fetch).revoke("dev/1");
  assert.equal(calls[0].url, "https://s/api/v1/devices/dev%2F1");
  assert.equal(calls[0].method, "DELETE");
});
