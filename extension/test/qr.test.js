import assert from "node:assert/strict";
import { test } from "node:test";
import { qrCode, qrPath } from "../lib/qr.js";

// zxing-cpp decoded this encoder's output at versions 1 to 38 when it was
// written. These tests guard the layout rules that a reader depends on.

test("the code grows with the text", () => {
  assert.equal(qrCode("a").length, 21);
  assert.equal(qrCode("x".repeat(100)).length, 41);
  assert.equal(qrCode("x".repeat(2000)).length, 169);
  assert.throws(() => qrCode("x".repeat(3000)), RangeError);
});

test("finder patterns sit in three corners", () => {
  const m = qrCode("selfpush-pair:1:abc");
  const n = m.length;
  for (const [x, y] of [[0, 0], [n - 7, 0], [0, n - 7]]) {
    assert.ok(m[y][x] && m[y + 6][x + 6] && m[y + 3][x + 3]);
    assert.ok(!m[y + 1][x + 1] && !m[y + 5][x + 5]);
  }
  assert.ok(m[n - 8][8], "dark module");
});

test("the path draws one square per dark module", () => {
  const m = [[true, false], [false, true]];
  assert.equal(qrPath(m), "M0 0h1v1h-1zM1 1h1v1h-1z");
});
