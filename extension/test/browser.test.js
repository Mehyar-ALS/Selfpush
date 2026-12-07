import assert from "node:assert/strict";
import { test } from "node:test";
import { browserName } from "../lib/browser.js";

const brands = (...names) => ({ userAgentData: { brands: names.map((brand) => ({ brand })) } });

test("the default device name uses the browser's own name", () => {
  assert.equal(browserName(brands("Not)A;Brand", "Chromium", "Google Chrome")), "Chrome");
  assert.equal(browserName(brands("Microsoft Edge", "Chromium", "Not_A Brand")), "Edge");
  assert.equal(browserName(brands("Chromium", "Not.A/Brand")), "Chromium");
  assert.equal(browserName({ userAgent: "Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0" }), "Firefox");
  assert.equal(browserName({}), "Browser");
});
