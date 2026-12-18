import { ext } from "./lib/browser.js";
import { errorMessage } from "./lib/api.js";
import { connection, pushTitles, saveTarget, sendPush } from "./lib/connection.js";
import { isWebAddress, linkPush, notePush } from "./lib/push.js";
import { fillTargets, targetName } from "./lib/targets.js";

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

// A popup closes when a file picker opens in Firefox, so files have their own page.
$("files").addEventListener("click", () => {
  ext.tabs.create({ url: ext.runtime.getURL("send.html") });
  window.close();
});

let page = null;
/** Whether the server keeps push titles. */
let titles = true;

const kind = () => (document.querySelector("input[name=kind]:checked")?.value ?? "page");

function showKind() {
  const note = kind() === "note";
  $("page-card").hidden = note;
  $("note-title").hidden = !note || !titles;
  $("note-label").textContent = note ? "Note" : "Note (optional)";
  $("note").required = note;
  $("note").rows = note ? 4 : 2;
  $("note").placeholder = note ? "Write a note" : "Add a message to this page";
  $("note").setCustomValidity("");
  if (!$("send").disabled) status("");
}
for (const radio of document.querySelectorAll("input[name=kind]")) radio.addEventListener("change", showKind);

async function start() {
  const c = await connection(ext);
  if (!c) {
    $("not-connected").hidden = false;
    return;
  }
  $("footer").hidden = false;
  titles = await pushTitles(ext, (on) => {
    if (!on && document.activeElement === $("title")) $("note").focus();
    titles = on;
    showKind();
  });
  $("account").textContent = c.username + " · " + new URL(c.server).host;

  // Phone shortcuts are optional. Sending still works if the background is unavailable.
  ext.runtime.sendMessage({ to: "background", op: "sharing" }).then((sharing) => {
    $("texts-link").hidden = !sharing?.phones?.length;
    $("mirror-link").hidden = !sharing?.mirror;
  }).catch(() => {});

  // activeTab: clicking the toolbar button lets the popup read this one tab.
  const [tab] = await ext.tabs.query({ active: true, currentWindow: true });
  page = { url: tab?.url ?? "", title: tab?.title ?? "" };
  $("page-title").textContent = page.title || page.url;
  $("page-url").textContent = page.url;
  if (!isWebAddress(page.url)) {
    // Browser pages such as the new tab page can't be sent; a note can.
    $("kind-page").disabled = true;
    $("kind-note").checked = true;
  }
  showKind();
  $("send-form").hidden = false;
  $(kind() === "note" && titles ? "title" : "note").focus();
  try {
    await fillTargets(ext, c, $("target"));
  } catch (error) {
    status(errorMessage(error), "error");
  }
}

$("note").addEventListener("input", () => $("note").setCustomValidity(""));
$("note").addEventListener("keydown", (event) => {
  if (event.key !== "Enter" || !(event.ctrlKey || event.metaKey) || event.isComposing) return;
  event.preventDefault();
  if (!event.repeat) $("send-form").requestSubmit();
});

$("send-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  if ($("send").disabled) return;
  const target = $("target").value;
  const push =
    kind() === "note"
      ? notePush({ title: titles ? $("title").value : "", note: $("note").value }, target)
      : linkPush({ ...page, note: $("note").value }, target);
  if (!push) {
    $("note").setCustomValidity("Write a note before sending.");
    $("note").reportValidity();
    return;
  }
  const destination = targetName($("target"));
  $("send").disabled = true;
  $("send-label").textContent = "Sending…";
  status("Sending…");
  try {
    await sendPush(ext, push);
    await saveTarget(ext, target);
    $("send-label").textContent = "Sent";
    $("send").querySelector("use").setAttribute("href", "icons/actions.svg#check");
    status("Sent to " + destination + ".", "ok");
    setTimeout(() => window.close(), 1200);
  } catch (error) {
    status(errorMessage(error), "error");
    $("send").disabled = false;
    $("send-label").textContent = "Send";
  }
});

start();
