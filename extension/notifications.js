// The notifications that paired phones mirror to this browser, with their
// buttons. A button goes to the phone end-to-end encrypted, through the
// background page, and the phone answers how it went.

import { ext } from "./lib/browser.js";
import { SESSION, resultMessage } from "./lib/phones.js";

const $ = (id) => document.getElementById(id);
const asked = new Map();
let scrolled = false;

function status(message, kind = "") {
  $("status").textContent = message;
  $("status").className = "status" + (kind ? " " + kind : "");
}

const elementId = (phone, item) => "item-" + phone + "-" + item;

async function draw() {
  const [{ show }, stored] = await Promise.all([
    ext.runtime.sendMessage({ to: "background", op: "sharing" }).then((a) => ({ show: a?.mirror === true })),
    ext.storage.session.get(SESSION.MIRRORED),
  ]);
  const mirrored = stored[SESSION.MIRRORED] ?? {};
  const items = Object.values(mirrored).flatMap((byId) => Object.values(byId));
  items.sort((a, b) => b.postedAt - a.postedAt);
  $("off").hidden = show;
  $("none").hidden = !show || items.length > 0;
  // Redrawing must not lose a reply the user is typing.
  const drafts = new Map([...$("items").querySelectorAll("input")].map((i) => [i.id, i.value]));
  const focused = document.activeElement instanceof HTMLInputElement ? document.activeElement : null;
  const caret = focused && [focused.selectionStart, focused.selectionEnd];
  $("items").replaceChildren(...items.map(entry));
  for (const [id, value] of drafts) {
    const input = document.getElementById(id);
    if (input) input.value = value;
  }
  const refocus = focused && document.getElementById(focused.id);
  if (refocus) {
    refocus.focus();
    refocus.setSelectionRange(...caret);
  }
  const target = decodeURIComponent(location.hash.slice(1));
  const split = target.indexOf(":");
  if (split > 0) {
    const element = document.getElementById(elementId(target.slice(0, split), target.slice(split + 1)));
    if (!scrolled && element) {
      element.scrollIntoView({ block: "center" });
      scrolled = true;
    }
    element?.classList.add("target");
  }
}

function entry(item) {
  const li = document.createElement("li");
  li.className = "mirror";
  li.id = elementId(item.phone, item.id);
  const where = document.createElement("p");
  where.className = "help";
  const at = new Date(item.postedAt);
  const time = document.createElement("time");
  time.dateTime = at.toISOString();
  time.textContent = at.toLocaleTimeString([], { timeStyle: "short" });
  where.append(item.app + " on " + item.phoneName + " · ", time);
  li.append(where);
  if (item.title) {
    const title = document.createElement("strong");
    title.textContent = item.title;
    li.append(title);
  }
  if (item.text) {
    const text = document.createElement("p");
    text.textContent = item.text;
    li.append(text);
  }
  const buttons = document.createElement("div");
  buttons.className = "actions";
  for (const action of item.actions.filter((a) => !a.input)) {
    buttons.append(button(action.title, "", () => act(item, action.index, action.title)));
  }
  if (item.dismiss) buttons.append(button("Dismiss", "secondary", () => act(item, null)));
  if (buttons.childElementCount) li.append(buttons);
  for (const action of item.actions.filter((a) => a.input)) li.append(inputForm(item, action));
  return li;
}

function button(label, className, onClick) {
  const b = document.createElement("button");
  b.type = "button";
  b.className = className;
  b.textContent = label;
  b.addEventListener("click", onClick);
  return b;
}

function inputForm(item, action) {
  const form = document.createElement("form");
  form.className = "inline-form";
  const id = elementId(item.phone, item.id) + "-" + action.index;
  const field = document.createElement("div");
  const label = document.createElement("label");
  label.htmlFor = id;
  label.textContent = action.title;
  const input = document.createElement("input");
  input.id = id;
  input.type = "text";
  input.required = true;
  input.maxLength = 2000;
  input.autocomplete = "off";
  field.append(label, input);
  const submit = document.createElement("button");
  submit.type = "submit";
  submit.textContent = "Send";
  form.append(field, submit);
  form.addEventListener("submit", (event) => {
    event.preventDefault();
    const text = input.value.trim();
    if (!text) return;
    act(item, action.index, action.title, text).then((sent) => {
      if (sent) input.value = "";
    });
  });
  return form;
}

async function act(item, action, title, text) {
  try {
    const answer = await ext.runtime.sendMessage({
      to: "background",
      op: "act",
      phone: item.phone,
      item: item.id,
      action,
      title,
      text,
    });
    if (!answer || answer.error) throw new Error(answer?.error ?? "Selfpush did not answer. Reload this page.");
    asked.set(answer.id, item.phoneName);
    status("Sent to " + item.phoneName + ".");
    return true;
  } catch (error) {
    status(error.message, "error");
    return false;
  }
}

ext.runtime.onMessage.addListener((message) => {
  if (message?.from !== "background" || message.type !== "result") return;
  const phoneName = asked.get(message.result.command);
  if (!phoneName) return;
  asked.delete(message.result.command);
  const why = resultMessage(message.result.outcome);
  status(why ? "Not done on " + phoneName + ". " + why : "Done on " + phoneName + ".", why ? "error" : "ok");
});

ext.storage.onChanged.addListener((changes, area) => {
  if (area === "session" && SESSION.MIRRORED in changes) draw();
  if (area === "local" && "e2ee" in changes) {
    const before = changes.e2ee.oldValue?.mirror?.show;
    if (before !== changes.e2ee.newValue?.mirror?.show) draw();
  }
});

draw();
