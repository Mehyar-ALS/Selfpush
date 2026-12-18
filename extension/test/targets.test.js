import assert from "node:assert/strict";
import { test } from "node:test";
import { saveTarget } from "../lib/connection.js";
import { fillTargets } from "../lib/targets.js";

globalThis.Option ??= class {
  constructor(text, value) {
    this.text = text;
    this.value = value;
  }
};

/** A <select> with only what fillTargets uses. */
function fakeSelect() {
  const options = [new Option("All devices", "all")];
  let value = "all";
  return {
    get options() {
      return options.map((o) => Object.assign(o, { remove: () => options.splice(options.indexOf(o), 1) }));
    },
    add: (option) => options.push(option),
    get value() {
      return value;
    },
    set value(v) {
      value = options.some((o) => o.value === v) ? v : "";
    },
    names: () => options.map((o) => o.text),
  };
}

function fakeExt() {
  const data = {};
  return {
    storage: {
      local: {
        get: async (key) => (key in data ? { [key]: structuredClone(data[key]) } : {}),
        set: async (values) => Object.assign(data, structuredClone(values)),
        remove: async (keys) => [keys].flat().forEach((k) => delete data[k]),
      },
    },
  };
}

const c = { server: "https://push.example.com", token: "tok" };
const answer = (devices) => async () => new Response(JSON.stringify({ devices }), { status: 200 });
const pixel = { id: "d2", name: "Pixel" };
const laptop = { id: "d3", name: "Laptop" };
const self = { id: "d1", name: "Firefox", current: true };

test("the last choice is picked from the saved list before the server answers", async () => {
  const ext = fakeExt();
  await saveTarget(ext, "d2");
  await fillTargets(ext, c, fakeSelect(), answer([self, pixel, laptop]));

  let release;
  const slow = () => new Promise((resolve) => { release = resolve; });
  const select = fakeSelect();
  const filling = fillTargets(ext, c, select, slow);
  await new Promise((resolve) => setTimeout(resolve, 0));
  assert.equal(select.value, "d2");
  assert.deepEqual(select.names(), ["All devices", "Laptop", "Pixel"]);

  release(new Response(JSON.stringify({ devices: [self, pixel] }), { status: 200 }));
  await filling;
  assert.deepEqual(select.names(), ["All devices", "Pixel"]);
  assert.equal(select.value, "d2");
});

test("a choice made while the list loads is kept", async () => {
  const ext = fakeExt();
  await fillTargets(ext, c, fakeSelect(), answer([pixel, laptop]));
  let release;
  const select = fakeSelect();
  const filling = fillTargets(ext, c, select, () => new Promise((resolve) => { release = resolve; }));
  await new Promise((resolve) => setTimeout(resolve, 0));
  select.value = "d3";
  release(new Response(JSON.stringify({ devices: [pixel, laptop] }), { status: 200 }));
  await filling;
  assert.equal(select.value, "d3");
});

test("without a saved list the server's answer fills the menu", async () => {
  const ext = fakeExt();
  await saveTarget(ext, "d3");
  const select = fakeSelect();
  await fillTargets(ext, c, select, answer([self, pixel, laptop]));
  assert.deepEqual(select.names(), ["All devices", "Laptop", "Pixel"]);
  assert.equal(select.value, "d3");
});

test("a server that cannot be reached leaves the saved list", async () => {
  const ext = fakeExt();
  await fillTargets(ext, c, fakeSelect(), answer([pixel]));
  const select = fakeSelect();
  await fillTargets(ext, c, select, async () => { throw new TypeError("offline"); });
  assert.deepEqual(select.names(), ["All devices", "Pixel"]);
});
