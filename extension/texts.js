// Reads and sends texts through a paired phone that shares them. Each question
// goes to the phone end-to-end encrypted, through the background page, and
// the phone answers the same way. Nothing here is saved.

import { ext } from "./lib/browser.js";
import { samePhoneNumber } from "./lib/payloads.js";
import { statusMessage } from "./lib/phones.js";

const $ = (id) => document.getElementById(id);
const WAIT_MS = 2 * 60 * 1000;

let phones = [];
let phone = null;
let thread = null;
let conversations = [];
const waiting = new Map();
const sending = new Map();

function status(message, kind = "") {
  $("status").textContent = message;
  $("status").className = "status" + (kind ? " " + kind : "");
}

const ANSWER_PROBLEMS = {
  NOT_ALLOWED: "no longer shares its texts. Turn on Share SMS with my other phones on it.",
  EXPIRED: "got the question too late. Try again.",
  NOT_PAIRED: "is no longer paired with this browser.",
};

function request(message) {
  return ext.runtime.sendMessage({ to: "background", ...message }).then((answer) => {
    if (!answer || answer.error) throw new Error(answer?.error ?? "Selfpush did not answer. Reload this page.");
    return answer;
  });
}

/** Asks the phone a question and waits for its answer. */
async function ask(question) {
  const asked = phone;
  status("Waiting for " + asked.name + "…");
  const { id } = await request({ op: "query", phone: asked.id, ...question });
  const answer = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      waiting.delete(id);
      reject(new Error(asked.name + " did not answer. Check that it is on and online, then try again."));
    }, WAIT_MS);
    waiting.set(id, { resolve, timer });
  });
  if (answer.outcome !== "OK") throw new Error(asked.name + " " + (ANSWER_PROBLEMS[answer.outcome] ?? "could not answer."));
  if (answer.sims) {
    asked.sims = answer.sims;
    asked.defaultSim = answer.defaultSim;
  }
  status("");
  return answer;
}

const sameDay = (a, b) => a.toDateString() === b.toDateString();

function time(ms) {
  const at = new Date(ms);
  const element = document.createElement("time");
  element.dateTime = at.toISOString();
  element.textContent = sameDay(at, new Date())
    ? at.toLocaleTimeString([], { timeStyle: "short" })
    : at.toLocaleString([], { dateStyle: "medium", timeStyle: "short" });
  return element;
}

// --------------------------------------------------------------- Phones

async function loadPhones() {
  phones = (await request({ op: "sharing" })).phones;
  const wanted = phone?.id ?? new URLSearchParams(location.search).get("phone");
  phone = phones.find((p) => p.id === wanted) ?? phones[0] ?? null;
  $("phone").replaceChildren(...phones.map((p) => new Option(p.name, p.id, false, p === phone)));
  $("phone-picker").hidden = phones.length < 2;
  $("none").hidden = Boolean(phone);
  if (!phone) {
    $("list").hidden = true;
    $("thread-view").hidden = true;
  }
}

$("phone").addEventListener("change", () => {
  phone = phones.find((p) => p.id === $("phone").value);
  thread = null;
  showList();
});

// ---------------------------------------------------------------- List

let listGeneration = 0;

async function showList() {
  thread = null;
  const generation = ++listGeneration;
  const asked = phone;
  conversations = [];
  $("conversations").replaceChildren();
  $("thread-view").hidden = true;
  $("list").hidden = false;
  $("contacts").replaceChildren();
  document.title = "Texts · Selfpush";
  try {
    const answer = await ask({});
    // A later list, or another phone, replaced this one while it waited.
    if (generation !== listGeneration || phone !== asked) return;
    conversations = answer.conversations;
    drawConversations();
  } catch (error) {
    if (generation === listGeneration) status(error.message, "error");
  }
}

function drawConversations() {
  $("conversations").replaceChildren(
    ...conversations.map((c) => {
      const button = row(c.name || c.address, c.at, (c.mine ? "You: " : "") + c.snippet);
      if (c.unread) button.classList.add("unread");
      button.addEventListener("click", () => openThread(c.address, c.name, c.thread));
      return item(button);
    }),
  );
  if (conversations.length === 0) {
    const empty = document.createElement("li");
    empty.className = "help";
    empty.textContent = "No conversations on " + phone.name + " yet.";
    $("conversations").append(empty);
  }
}

function row(title, at, detail) {
  const button = document.createElement("button");
  button.type = "button";
  button.className = "row";
  const name = document.createElement("strong");
  name.textContent = title;
  const snippet = document.createElement("span");
  snippet.className = "snippet";
  snippet.textContent = detail;
  button.append(name, at ? time(at) : document.createElement("span"), snippet);
  return button;
}

function item(child) {
  const li = document.createElement("li");
  li.append(child);
  return li;
}

$("new-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const search = $("to").value.trim();
  if (!search) return;
  try {
    const { contacts } = await ask({ search });
    const choices = contacts.map((c) => {
      const button = row(c.name, null, c.number + (c.label ? " · " + c.label : ""));
      button.addEventListener("click", () => openAddress(c.number, c.name));
      return item(button);
    });
    // A number typed in full can be texted even when no contact has it.
    if (/^\+?[\d\s()-]{3,}$/.test(search) && !contacts.some((c) => samePhoneNumber(c.number, search))) {
      const button = row(search, null, "Text this number");
      button.addEventListener("click", () => openAddress(search, null));
      choices.unshift(item(button));
    }
    $("contacts").replaceChildren(...choices);
    if (choices.length === 0) status("No contact on " + phone.name + " matches " + search + ".");
  } catch (error) {
    status(error.message, "error");
  }
});

// -------------------------------------------------------------- Thread

/** Opens the conversation with [address]: the known one, or a new one. */
async function openAddress(address, name) {
  if (conversations.length === 0) {
    try {
      conversations = (await ask({})).conversations;
    } catch (error) {
      status(error.message, "error");
    }
  }
  const known = conversations.find((c) => samePhoneNumber(c.address, address));
  await openThread(known?.address ?? address, known?.name ?? name, known?.thread ?? null);
}

async function openThread(address, name, id) {
  thread = { id, address, name, messages: [], more: false };
  $("list").hidden = true;
  $("thread-view").hidden = false;
  $("thread-heading").textContent = name ? name + " (" + address + ")" : address;
  document.title = (name || address) + " · Texts · Selfpush";
  $("messages").replaceChildren();
  $("older-row").hidden = true;
  drawSims();
  if (id !== null) await loadMessages();
  else status("");
}

async function loadMessages(before) {
  const current = thread;
  try {
    const answer = await ask({ thread: current.id, before });
    if (thread !== current) return;
    // The phone lists newest first; the page shows oldest first.
    const page = answer.messages.slice().reverse();
    current.messages = before ? [...page, ...current.messages] : page;
    current.more = answer.more;
    drawMessages(!before);
  } catch (error) {
    if (thread === current) status(error.message, "error");
  }
}

const STATE_LABELS = { SENT: "Sent", SENDING: "Sending…", FAILED: "Not sent" };

function bubble(message) {
  const li = document.createElement("li");
  const mine = message.state && message.state !== "RECEIVED";
  li.className = "bubble" + (mine ? " mine" : "") + (message.state === "FAILED" ? " failed" : "");
  li.append(message.text || (message.mms ? "Picture or other media" : ""));
  const meta = document.createElement("span");
  meta.className = "meta";
  if (message.at) meta.append(time(message.at));
  const label = message.note ?? STATE_LABELS[message.state];
  if (label) meta.append((message.at ? " · " : "") + label);
  li.append(meta);
  return li;
}

function drawMessages(toNewest) {
  const pending = [...sending.values()].filter((s) => s.thread === thread);
  $("messages").replaceChildren(...thread.messages.map(bubble), ...pending.map((s) => bubble(s.message)));
  $("older-row").hidden = !thread.more;
  // Firefox has no scroll-initial-target, so the page scrolls itself. Focus stays put.
  if (toNewest) $("messages").lastElementChild?.scrollIntoView({ block: "end" });
}

$("older").addEventListener("click", () => {
  const oldest = thread.messages[0];
  if (oldest) loadMessages(oldest.at);
});

$("back").addEventListener("click", showList);

function drawSims() {
  const sims = phone.sims ?? [];
  $("sim-picker").hidden = sims.length < 2;
  $("sim").replaceChildren(...sims.map((s) => new Option(s.name, String(s.id), false, s.id === phone.defaultSim)));
}

// -------------------------------------------------------------- Compose

$("text").addEventListener("keydown", (event) => {
  if (event.key !== "Enter" || event.shiftKey) return;
  // An input method may use Enter to accept a word; that Enter must not send.
  if (event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  $("compose").requestSubmit();
});

$("compose").addEventListener("submit", async (event) => {
  event.preventDefault();
  const text = $("text").value.trim();
  if (!text || !thread) return;
  const sims = phone.sims ?? [];
  const sim = sims.length > 1 ? Number($("sim").value) : undefined;
  $("send").disabled = true;
  try {
    const { id } = await request({ op: "send", phone: phone.id, address: thread.address, text, sim });
    const entry = { thread, message: { text, state: "SENDING", note: "Waiting for " + phone.name + "…" } };
    entry.timer = setTimeout(() => {
      entry.message.note = phone.name + " did not answer yet. The text may still go when it comes online.";
      if (thread === entry.thread) drawMessages(false);
    }, WAIT_MS);
    sending.set(id, entry);
    $("text").value = "";
    drawMessages(true);
  } catch (error) {
    status(error.message, "error");
  } finally {
    $("send").disabled = false;
  }
});

async function onStatus(result) {
  const entry = sending.get(result.command);
  if (!entry) return;
  clearTimeout(entry.timer);
  sending.delete(result.command);
  if (result.outcome !== "SENT") {
    status("Your text to " + result.to + " was not sent. " + statusMessage(result.outcome), "error");
    entry.message.state = "FAILED";
    entry.message.note = "Not sent";
    entry.thread.messages.push(entry.message);
    if (thread === entry.thread) drawMessages(true);
    return;
  }
  if (thread !== entry.thread) return;
  if (thread.id === null) {
    // A first text starts a conversation; find it to show the phone's copy.
    conversations = (await ask({}).catch(() => ({ conversations }))).conversations;
    thread.id = conversations.find((c) => samePhoneNumber(c.address, thread.address))?.thread ?? null;
  }
  if (thread.id !== null) await loadMessages();
  else {
    entry.message.state = "SENT";
    entry.message.note = null;
    thread.messages.push(entry.message);
    drawMessages(true);
  }
}

// -------------------------------------------------------------- Events

ext.runtime.onMessage.addListener((message) => {
  if (message?.from !== "background") return;
  if (message.type === "answer") {
    const wait = waiting.get(message.answer.query);
    if (wait) {
      clearTimeout(wait.timer);
      waiting.delete(message.answer.query);
      wait.resolve(message.answer);
    }
  } else if (message.type === "status") {
    onStatus(message.status);
  } else if (message.type === "text" && message.phone === phone?.id) {
    onText();
  } else if (message.type === "sharing") {
    loadPhones().then(() => {
      if (phone && $("list").hidden && $("thread-view").hidden) showList();
    });
  }
});

async function onText() {
  if (!thread) return showList();
  const { texts = [] } = await ext.storage.session.get("texts");
  const newest = texts.find((t) => t.phone === phone.id);
  if (newest && samePhoneNumber(newest.address, thread.address)) await loadMessages();
}

async function start() {
  try {
    await loadPhones();
  } catch (error) {
    status(error.message, "error");
    return;
  }
  if (!phone) return;
  const address = new URLSearchParams(location.search).get("address");
  if (address) await openAddress(address, null);
  else await showList();
}

start();
