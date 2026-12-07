import { browserName, ext } from "./lib/browser.js";
import { client, errorMessage, parseEnrollment, serverOrigin } from "./lib/api.js";
import { connection, forget, saveConnection } from "./lib/connection.js";
import { receivePrefs, saveReceivePrefs } from "./lib/receive.js";

const $ = (id) => document.getElementById(id);

const OS_NAMES = { linux: "Linux", mac: "macOS", win: "Windows", android: "Android", openbsd: "OpenBSD" };

function status(message, kind = "") {
  $("status").textContent = message;
  $("status").className = "status" + (kind ? " " + kind : "");
}

async function show() {
  const c = await connection(ext);
  $("connect").hidden = Boolean(c);
  $("connected").hidden = !c;
  if (c) {
    $("info-server").textContent = c.server;
    $("info-user").textContent = c.username;
    $("info-device").textContent = c.deviceName;
    $("open-links").checked = (await receivePrefs(ext)).openLinks;
  } else if (!$("name").value) {
    const { os } = await ext.runtime.getPlatformInfo();
    $("name").value = browserName() + " on " + (OS_NAMES[os] ?? os);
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

// A credential the popup or menu found revoked shows the form again.
ext.storage.onChanged.addListener(show);
show();
