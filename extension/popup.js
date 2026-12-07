import { ext } from "./lib/browser.js";
import { client, errorMessage } from "./lib/api.js";
import { connection, lastTarget, saveTarget, sendPush } from "./lib/connection.js";
import { isWebAddress, linkPush } from "./lib/push.js";

const $ = (id) => document.getElementById(id);

function status(message, kind = "") {
  $("status").textContent = message;
  $("status").className = "status" + (kind ? " " + kind : "");
}

function openSettings() {
  ext.runtime.openOptionsPage();
  window.close();
}
$("open-settings").addEventListener("click", openSettings);
$("settings-link").addEventListener("click", (event) => {
  event.preventDefault();
  openSettings();
});

let page = null;

async function start() {
  const c = await connection(ext);
  if (!c) {
    $("not-connected").hidden = false;
    return;
  }
  $("footer").hidden = false;
  $("account").textContent = c.username + " · " + new URL(c.server).host;

  // activeTab: clicking the toolbar button lets the popup read this one tab.
  const [tab] = await ext.tabs.query({ active: true, currentWindow: true });
  page = { url: tab?.url ?? "", title: tab?.title ?? "" };
  $("page-title").textContent = page.title || page.url;
  $("page-url").textContent = page.url;
  $("send-form").hidden = false;
  if (!isWebAddress(page.url)) {
    $("send").disabled = true;
    status("Only web pages can be sent. This one is a browser page.", "error");
    return;
  }
  $("note").focus();
  loadTargets(c);
}

/** Fills the To menu with the account's other devices, keeping the last choice. */
async function loadTargets(c) {
  const chosen = await lastTarget(ext);
  try {
    const devices = await client(c.server, c.token).devices();
    for (const device of devices.filter((d) => !d.current).sort((a, b) => a.name.localeCompare(b.name))) {
      $("target").add(new Option(device.name, device.id));
    }
  } catch (error) {
    if (error.disconnected) {
      status(errorMessage(error), "error");
      return;
    }
    // Sending to all devices still works without the list.
  }
  $("target").value = [...$("target").options].some((o) => o.value === chosen) ? chosen : "all";
}

$("send-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const target = $("target").value;
  const push = linkPush({ ...page, note: $("note").value }, target);
  if (!push) return;
  $("send").disabled = true;
  status("Sending…");
  try {
    await sendPush(ext, push);
    await saveTarget(ext, target);
    const to = target === "all" ? "all your devices" : $("target").selectedOptions[0].text;
    status("Sent to " + to + ".", "ok");
    setTimeout(() => window.close(), 1200);
  } catch (error) {
    status(errorMessage(error), "error");
    $("send").disabled = false;
  }
});

start();
