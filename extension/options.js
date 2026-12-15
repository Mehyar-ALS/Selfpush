import { browserName, ext } from "./lib/browser.js";
import { client, errorMessage, parseEnrollment, serverOrigin } from "./lib/api.js";
import { connection, forget, saveConnection } from "./lib/connection.js";
import { E2eeError, e2ee } from "./lib/device.js";
import { qrCode, qrPath } from "./lib/qr.js";
import { receivePrefs, saveReceivePrefs } from "./lib/receive.js";

const $ = (id) => document.getElementById(id);

const OS_NAMES = { linux: "Linux", mac: "macOS", win: "Windows", android: "Android", openbsd: "OpenBSD" };

function status(message, kind = "") {
  $("status").textContent = message;
  $("status").className = "status" + (kind ? " " + kind : "");
}

$("version").textContent = " " + ext.runtime.getManifest().version;

async function show() {
  const c = await connection(ext);
  $("connect").hidden = Boolean(c);
  $("connected").hidden = !c;
  if (c) {
    $("info-server").textContent = c.server;
    $("info-user").textContent = c.username;
    $("info-device").textContent = c.deviceName;
    $("open-links").checked = (await receivePrefs(ext)).openLinks;
    await showPhones();
  } else {
    stopPairing();
    $("phones").hidden = true;
    if (!$("name").value) {
      const { os } = await ext.runtime.getPlatformInfo();
      $("name").value = browserName() + " on " + (OS_NAMES[os] ?? os);
    }
  }
}

$("connect-form").addEventListener("submit", (event) => {
  event.preventDefault();
  const { key, server: fromLink } = parseEnrollment($("key").value);
  const server = fromLink ?? serverOrigin($("server").value);
  if (!key) {
    status("Enter the enrollment key from the Devices page.", "error");
    $("key").setAttribute("aria-invalid", "true");
    $("key").focus();
    return;
  }
  $("key").removeAttribute("aria-invalid");
  if (!server) {
    status("Enter your server's address, such as push.example.com. It must use HTTPS.", "error");
    $("server").setAttribute("aria-invalid", "true");
    $("server").focus();
    return;
  }
  $("server").removeAttribute("aria-invalid");
  // Browsers allow the access prompt only straight from the click, before any await.
  const granted = ext.permissions.request({ origins: [server + "/*"] });
  connect(granted, server, key, $("name").value.trim());
});

async function connect(granted, server, key, name) {
  if (!(await granted)) {
    status("Selfpush needs access to " + server + " to connect. Try again and choose Allow.", "error");
    return;
  }
  $("connect-button").disabled = true;
  status("Connecting…");
  try {
    const result = await client(server, null).exchange(key, name);
    await saveConnection(ext, {
      server,
      token: result.token,
      deviceId: result.device.id,
      deviceName: result.device.name,
      username: result.username,
    });
    $("key").value = "";
    status("Connected. This browser is now one of your devices.", "ok");
    await show();
  } catch (error) {
    status(errorMessage(error), "error");
  } finally {
    $("connect-button").disabled = false;
  }
}

$("disconnect").addEventListener("click", async () => {
  const c = await connection(ext);
  if (!c) return show();
  $("disconnect").disabled = true;
  try {
    await client(c.server, c.token).revoke(c.deviceId);
  } catch (error) {
    // Already removed on the website: nothing left to undo there.
    if (!error.disconnected) {
      status(errorMessage(error) + " This browser was not disconnected.", "error");
      $("disconnect").disabled = false;
      return;
    }
  }
  await forget(ext, c.server);
  $("disconnect").disabled = false;
  status("Disconnected. This browser is no longer one of your devices.", "ok");
  await show();
});

$("open-links").addEventListener("change", async () => {
  await saveReceivePrefs(ext, { openLinks: $("open-links").checked });
});

// ------------------------------------------------------------ Your phones

const device = e2ee(ext);
const POLL_MS = 2000;
let pairing = null;

const PEER_STATES = {
  PAIRED: (p) => (p.vouchedByName ? "Paired through " + p.vouchedByName : "Paired"),
  UNPAIRED: () => "Not paired",
  NOT_READY: () => "Can't be paired yet: its app has no encryption keys. Open Selfpush on it, and update it if needed.",
  KEYS_CHANGED: () => "Keys changed. The server lists other keys than the ones you checked. Forget it, then pair again.",
  GONE: () => "No longer signed in",
};

function failed(error) {
  status(error instanceof E2eeError ? error.message : errorMessage(error), "error");
}

async function showPhones() {
  $("phones").hidden = false;
  $("mirror-show").checked = (await device.state()).mirror.show;
  let peers;
  try {
    peers = await device.peers();
  } catch (error) {
    $("peers").replaceChildren();
    $("peers-empty").hidden = false;
    $("peers-empty").textContent = "Couldn't reach the server to list your devices.";
    return;
  }
  $("peers-empty").hidden = peers.length > 0;
  $("peers-empty").textContent = "No other devices are signed in to this account.";
  $("peers").replaceChildren(...peers.map(peerItem));
}

function peerItem(peer) {
  const item = document.createElement("li");
  const name = document.createElement("strong");
  name.textContent = peer.name;
  const state = document.createElement("span");
  state.className = "help";
  state.textContent = PEER_STATES[peer.status](peer);
  item.append(name, " ", state);
  if (peer.status !== "UNPAIRED" && peer.status !== "NOT_READY") {
    const forgetButton = document.createElement("button");
    forgetButton.type = "button";
    forgetButton.className = "secondary";
    forgetButton.textContent = "Forget";
    forgetButton.setAttribute("aria-label", "Forget " + peer.name);
    forgetButton.addEventListener("click", async () => {
      await device.forgetDevice(peer.id);
      status(peer.name + " is forgotten. Pair again to get its texts here.", "ok");
      await showPhones();
    });
    item.append(" ", forgetButton);
  }
  return item;
}

function drawCode(text) {
  const modules = qrCode(text);
  const quiet = 4;
  const size = modules.length + quiet * 2;
  const svg = $("pair-code");
  const ns = "http://www.w3.org/2000/svg";
  svg.setAttribute("viewBox", `0 0 ${size} ${size}`);
  const background = document.createElementNS(ns, "rect");
  background.setAttribute("width", size);
  background.setAttribute("height", size);
  background.setAttribute("fill", "#fff");
  const dark = document.createElementNS(ns, "path");
  dark.setAttribute("d", qrPath(modules));
  dark.setAttribute("fill", "#000");
  dark.setAttribute("transform", `translate(${quiet} ${quiet})`);
  svg.replaceChildren(svg.querySelector("title"), background, dark);
}

function stopPairing(message, kind) {
  if (pairing) clearTimeout(pairing.timer);
  pairing = null;
  $("pairing").hidden = true;
  $("pair-start-row").hidden = false;
  if (message) status(message, kind);
}

$("pair-start").addEventListener("click", async () => {
  $("pair-start").disabled = true;
  status("Making a pairing code…");
  try {
    const code = await device.startPairing();
    pairing = { code, timer: 0, check: null };
    drawCode(code.qrText);
    $("pair-code-step").hidden = false;
    $("pair-words-step").hidden = true;
    $("pairing").hidden = false;
    $("pair-start-row").hidden = true;
    status("");
    poll();
  } catch (error) {
    failed(error);
  } finally {
    $("pair-start").disabled = false;
  }
});

async function poll() {
  const current = pairing;
  if (!current) return;
  if (Date.now() / 1000 > current.code.expiresAt) {
    stopPairing("The code expired. Choose Pair with a phone to show a new one.", "error");
    return;
  }
  try {
    const check = await device.checkForHello(current.code);
    if (pairing !== current) return;
    if (check) {
      current.check = check;
      $("pair-compare").textContent =
        "Compare these words with the words on " + check.name + ". Pair only if they are exactly the same.";
      $("pair-words").textContent = check.words.join(" ");
      $("pair-code-step").hidden = true;
      $("pair-words-step").hidden = false;
      $("words-match").focus();
      return;
    }
  } catch (error) {
    if (pairing !== current) return;
    stopPairing();
    failed(error);
    return;
  }
  current.timer = setTimeout(poll, POLL_MS);
}

$("words-match").addEventListener("click", async () => {
  const check = pairing?.check;
  if (!check) return;
  $("words-match").disabled = true;
  try {
    await device.confirm(check, () => {});
    stopPairing(
      "Paired with " + check.name + ". Confirm on " + check.name + " too, if you haven't yet. Your other paired devices accept this browser the next time they sync.",
      "ok",
    );
    ext.runtime.sendMessage({ to: "background", op: "sync" }).catch(() => {});
  } catch (error) {
    stopPairing();
    failed(error);
  } finally {
    $("words-match").disabled = false;
    await showPhones();
  }
});

$("words-differ").addEventListener("click", () => {
  stopPairing(
    "Not paired. Different words mean the messages didn't come straight from your phone. Nothing was saved. Try again; if the words differ again, don't pair, and check who can change your server.",
    "error",
  );
});

$("pair-cancel").addEventListener("click", () => stopPairing());

$("mirror-show").addEventListener("change", async () => {
  const on = $("mirror-show").checked;
  const answer = await ext.runtime.sendMessage({ to: "background", op: "mirror", on }).catch(() => null);
  if (!answer || answer.error) {
    $("mirror-show").checked = !on;
    status("The setting was not saved. Try again.", "error");
  }
});

// A credential the popup or menu found revoked shows the form again; a phone
// that joined through another device shows up in the list.
ext.storage.onChanged.addListener((changes, area) => {
  if (area !== "local") return;
  if ("connection" in changes) show();
  else if ("e2ee" in changes && !$("phones").hidden) {
    const before = changes.e2ee.oldValue?.pins?.length ?? 0;
    const after = changes.e2ee.newValue?.pins?.length ?? 0;
    if (before !== after) showPhones();
    $("mirror-show").checked = Boolean(changes.e2ee.newValue?.mirror?.show);
  }
});
show();
