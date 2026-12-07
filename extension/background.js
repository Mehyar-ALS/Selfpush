// The background event page: the right-click menu, and receiving pushes.
// The browser unloads it when idle (Firefox's event page, Chrome's service
// worker), so what must last lives in storage.

import { ext } from "./lib/browser.js";
import { ApiError, client, errorMessage } from "./lib/api.js";
import { connection, forget, sendPush } from "./lib/connection.js";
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

/** Fetches and shows new pushes, one run at a time; a request during a run starts one more. */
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
    } while (again);
  })().finally(() => {
    syncing = null;
  });
  return syncing;
}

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
