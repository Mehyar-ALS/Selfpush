// The background event page: the right-click menu, and receiving pushes.
// The browser unloads it when idle (Firefox's event page, Chrome's service
// worker), so what must last lives in storage.

import { ext } from "./lib/browser.js";
import { ApiError, client, errorMessage } from "./lib/api.js";
import { connection, forget, sendPush } from "./lib/connection.js";
import { e2ee } from "./lib/device.js";
import { SESSION, droppedPayload, handlePayload, joinedNote, pageRequest } from "./lib/phones.js";
import { isWebAddress, linkPush, selectionPush } from "./lib/push.js";
import { eventStreamParser, notificationFor, receivePrefs, sync } from "./lib/receive.js";

const MENUS = [
  { id: "send-page", title: "Send page to Selfpush", contexts: ["page"] },
  { id: "send-link", title: "Send link to Selfpush", contexts: ["link"] },
  { id: "send-selection", title: "Send selected text to Selfpush", contexts: ["selection"] },
];

// Menus are created again on each start, so they match this version.
async function createMenus() {
  await ext.contextMenus.removeAll();
  for (const menu of MENUS) ext.contextMenus.create(menu);
}
ext.runtime.onInstalled.addListener(createMenus);
ext.runtime.onStartup.addListener(createMenus);

ext.contextMenus.onClicked.addListener(async (info, tab) => {
  const push = menuPush(info, tab);
  if (!push) {
    await flag("!", "This can't be sent: only web pages and links can.");
    return;
  }
  try {
    await sendPush(ext, push);
    await flag("✓", "Sent to all your devices.");
  } catch (error) {
    if (error.code === "NOT_CONNECTED" || error.disconnected) ext.runtime.openOptionsPage();
    await flag("!", errorMessage(error));
  }
});

/** The push for a menu choice; menus send to every device. */
function menuPush(info, tab) {
  switch (info.menuItemId) {
    case "send-page":
      return linkPush({ url: info.pageUrl ?? tab?.url, title: tab?.title }, "all");
    case "send-link":
      return linkPush({ url: info.linkUrl, title: info.linkText }, "all");
    case "send-selection":
      return selectionPush({ text: info.selectionText, pageTitle: tab?.title, pageUrl: info.pageUrl ?? tab?.url }, "all");
  }
  return null;
}

/**
 * Shows the outcome on the toolbar button: a mark on the icon, and the
 * reason in its tooltip. The mark clears after a few seconds.
 */
async function flag(mark, reason) {
  const ok = mark === "✓";
  await ext.action.setBadgeBackgroundColor({ color: ok ? "#087b59" : "#a4161a" });
  await ext.action.setBadgeTextColor?.({ color: "#ffffff" });
  await ext.action.setBadgeText({ text: mark });
  await ext.action.setTitle({ title: "Selfpush: " + reason });
  setTimeout(() => {
    ext.action.setBadgeText({ text: "" });
    ext.action.setTitle({ title: "Send to Selfpush" });
  }, ok ? 3000 : 8000);
}

// Receiving. The live stream tells this page at once when something arrives;
// the alarm wakes it every half minute, so pushes still come while the browser
// has put the page to sleep and the stream is closed.

const ALARM = "receive";
const RETRY_MS = 5000;

let syncing = null;
let again = false;

/** Fetches and shows new pushes and phone messages, one run at a time; a request during a run starts one more. */
function receive() {
  if (syncing) {
    again = true;
    return syncing;
  }
  syncing = (async () => {
    do {
      again = false;
      const c = await connection(ext);
      if (!c) return;
      try {
        await sync(ext, client(c.server, c.token), c.deviceId, (push) => show(push, c.server));
      } catch (error) {
        if (error instanceof ApiError && error.disconnected) await forget(ext, c.server);
        // Offline or a server error: the next hint or alarm tries again.
        return;
      }
      await receiveFromPhones();
    } while (again);
  })().finally(() => {
    syncing = null;
  });
  return syncing;
}

/** Sends queued messages to paired phones and handles theirs. Does nothing until this browser is paired. */
async function receiveFromPhones() {
  const device = e2ee(ext);
  const names = new Map();
  try {
    await device.receive({
      handle: async (from, fromName, type, body) => {
        names.set(from, fromName);
        await present(await handlePayload(ext, device, from, fromName, type, body));
      },
      joined: (name, by) => present({ notes: [joinedNote(name, by)] }).catch(() => {}),
      failed: (item, code) => present(droppedPayload(item, code, (id) => names.get(id) ?? "your phone")).catch(() => {}),
    });
  } catch (error) {
    // Offline, or this browser's keys need the user: the options page says so.
    if (!(error instanceof ApiError)) console.warn("Selfpush could not receive from paired devices:", error.message);
  }
}

// Firefox shows no buttons or second line on notifications.
const RICH_NOTIFICATIONS = typeof ext.runtime.getBrowserInfo !== "function";

/** Shows notifications, closes others, and tells open extension pages what changed. */
async function present({ notes = [], clears = [], events = [] }) {
  for (const id of clears) {
    await forgetAlert(id);
    await ext.notifications.clear(id);
  }
  for (const note of notes) await notify(note);
  for (const event of events) ext.runtime.sendMessage({ from: "background", ...event }).catch(() => {});
}

async function notify(note) {
  const buttons = RICH_NOTIFICATIONS ? note.buttons ?? [] : [];
  const click = RICH_NOTIFICATIONS ? note.click : note.clickWithoutButtons ?? note.click;
  const alerts = (await ext.storage.session.get(SESSION.ALERTS))[SESSION.ALERTS] ?? {};
  alerts[note.id] = { click: click ?? null, buttons: buttons.map((b) => b.act) };
  await ext.storage.session.set({ [SESSION.ALERTS]: alerts });
  const options = {
    type: "basic",
    iconUrl: ext.runtime.getURL("icons/icon-128.png"),
    title: note.title,
    message: note.message,
  };
  if (RICH_NOTIFICATIONS) {
    if (note.context) options.contextMessage = note.context;
    if (buttons.length) options.buttons = buttons.map((b) => ({ title: b.title }));
  } else if (note.context) {
    options.message = note.message + "\n" + note.context;
  }
  await ext.notifications.create(note.id, options);
}

async function forgetAlert(id) {
  const alerts = (await ext.storage.session.get(SESSION.ALERTS))[SESSION.ALERTS] ?? {};
  const alert = alerts[id];
  if (alert) {
    delete alerts[id];
    await ext.storage.session.set({ [SESSION.ALERTS]: alerts });
  }
  return alert ?? null;
}

/** Does what a notification click or button stands for: copy a code, open a page, or act on a phone. */
async function perform(act) {
  if (!act) return;
  if (act.copy) {
    try {
      await copy(act.copy);
      await flag("✓", "Code " + act.copy + " copied.");
    } catch {
      await flag("!", "The code could not be copied. It is " + act.copy + ".");
    }
  } else if (act.open) {
    const tab = await ext.tabs.create({ url: ext.runtime.getURL(act.open), active: true });
    await ext.windows.update(tab.windowId, { focused: true });
  } else if (act.action) {
    await pageRequest(ext, e2ee(ext), { op: "act", ...act.action });
    receive();
  }
}

/**
 * Puts [text] on the clipboard. Chrome's service worker has no page, so an
 * offscreen document copies there; Firefox's background page copies itself.
 */
async function copy(text) {
  if (!ext.offscreen) {
    await navigator.clipboard.writeText(text);
    return;
  }
  const url = "offscreen.html";
  const open = await ext.runtime.getContexts({ contextTypes: ["OFFSCREEN_DOCUMENT"] });
  if (open.length === 0) {
    await ext.offscreen.createDocument({ url, reasons: ["CLIPBOARD"], justification: "Copy a one-time code from a text." });
  }
  try {
    const copied = await ext.runtime.sendMessage({ to: "offscreen", copy: text });
    if (copied !== true) throw new Error("Not copied");
  } finally {
    await ext.offscreen.closeDocument().catch(() => {});
  }
}

ext.notifications.onButtonClicked?.addListener(async (id, index) => {
  const alert = await forgetAlert(id);
  ext.notifications.clear(id);
  await perform(alert?.buttons[index]);
});

ext.notifications.onClosed.addListener((id) => {
  forgetAlert(id);
});

// Requests from the texts and notifications pages.
ext.runtime.onMessage.addListener((message, _sender, reply) => {
  if (message?.to !== "background") return false;
  (async () => {
    const out = await pageRequest(ext, e2ee(ext), message);
    if (out.clears) await present({ clears: out.clears });
    if (out.queued) receive();
    return out.answer;
  })().then(reply, (error) => reply({ error: error.message }));
  return true;
});

/** What a click on each notification opens, kept while the browser runs. */
const CLICKS = "clicks";

async function show(push, server) {
  const note = notificationFor(push, server);
  const click = { url: note.url };
  if (push.type === "link" && isWebAddress(push.url) && (await receivePrefs(ext)).openLinks) {
    const tab = await ext.tabs.create({ url: push.url, active: false }).catch(() => null);
    if (tab) {
      click.tabId = tab.id;
      note.message = "Opened in a new tab.\n" + note.message;
    }
  }
  const clicks = (await ext.storage.session.get(CLICKS))[CLICKS] ?? {};
  clicks[push.id] = click;
  await ext.storage.session.set({ [CLICKS]: clicks });
  await ext.notifications.create(push.id, {
    type: "basic",
    iconUrl: ext.runtime.getURL("icons/icon-128.png"),
    title: note.title,
    message: note.message,
  });
}

ext.notifications.onClicked.addListener(async (id) => {
  const alert = await forgetAlert(id);
  if (alert) {
    ext.notifications.clear(id);
    await perform(alert.click);
    return;
  }
  const clicks = (await ext.storage.session.get(CLICKS))[CLICKS] ?? {};
  const click = clicks[id];
  ext.notifications.clear(id);
  if (!click) return;
  delete clicks[id];
  await ext.storage.session.set({ [CLICKS]: clicks });
  // The tab the link opened in, when it is still there; otherwise a new one.
  const tab = click.tabId === undefined ? null : await ext.tabs.update(click.tabId, { active: true }).catch(() => null);
  if (tab) {
    await ext.windows.update(tab.windowId, { focused: true });
  } else {
    const created = await ext.tabs.create({ url: click.url, active: true });
    await ext.windows.update(created.windowId, { focused: true });
  }
});

let live = null;

/** Keeps one live stream open to the server while this page is awake. */
async function listen() {
  if (live) return;
  const c = await connection(ext);
  if (!c) return;
  const controller = new AbortController();
  live = { controller, token: c.token };
  let wait = RETRY_MS;
  try {
    const response = await fetch(c.server + "/api/v1/live", {
      headers: { Accept: "text/event-stream", Authorization: "Bearer " + c.token },
      credentials: "omit",
      cache: "no-store",
      signal: controller.signal,
    });
    if (response.ok && response.body) {
      // Anything sent while the stream was closed is read once it opens.
      receive();
      const feed = eventStreamParser((name) => {
        if (name === "changed") receive();
      });
      const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
      for (;;) {
        const { value, done } = await reader.read();
        if (done) break;
        feed(value);
      }
    } else if (response.status === 429) {
      wait = 30000;
    } else {
      // Refused: receive() finds out why, and forgets a revoked connection.
      receive();
      wait = 60000;
    }
  } catch {
    // Offline, or closed on purpose.
  }
  if (live?.controller === controller) live = null;
  if (!controller.signal.aborted) setTimeout(listen, wait);
}

function stopListening() {
  live?.controller.abort();
  live = null;
}

async function wake() {
  if (!(await connection(ext))) {
    stopListening();
    return;
  }
  if (!(await ext.alarms.get(ALARM))) ext.alarms.create(ALARM, { periodInMinutes: 0.5 });
  listen();
  receive();
}

ext.alarms.onAlarm.addListener((alarm) => {
  if (alarm.name === ALARM) wake();
});

ext.storage.onChanged.addListener((changes, area) => {
  if (area !== "local" || !("connection" in changes)) return;
  // A new or removed connection: close the old stream, then start over.
  stopListening();
  if (!changes.connection.newValue) ext.alarms.clear(ALARM);
  wake();
});

wake();
