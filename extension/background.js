// The background event page: the right-click menu. Firefox unloads it when
// idle, so it keeps no state of its own; everything lives in storage.

import { errorMessage } from "./lib/api.js";
import { sendPush } from "./lib/connection.js";
import { linkPush, selectionPush } from "./lib/push.js";

const ext = globalThis.browser;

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
