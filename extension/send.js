import { ext } from "./lib/browser.js";
import { client, errorMessage } from "./lib/api.js";
import { connection, forget, pushTitles, saveTarget } from "./lib/connection.js";
import { notePush } from "./lib/push.js";
import { fillTargets, targetName } from "./lib/targets.js";
import { sendFiles } from "./lib/upload.js";

const $ = (id) => document.getElementById(id);

let c = null;
let sending = false;

function status(message, kind = "") {
  $("status").textContent = message;
  $("status").className = "status" + (kind ? " " + kind : "");
}

function setFiles(files) {
  const list = new DataTransfer();
  for (const file of files) list.items.add(file);
  $("files").files = list.files;
}

const hasFiles = (event) => event.dataTransfer?.types.includes("Files");

// Dropping files anywhere on the page adds them to the file field.
document.addEventListener("dragover", (event) => {
  if (!hasFiles(event) || sending) return;
  event.preventDefault();
  event.dataTransfer.dropEffect = "copy";
  document.body.classList.add("dropping");
});
document.addEventListener("dragleave", (event) => {
  if (!event.relatedTarget) document.body.classList.remove("dropping");
});
document.addEventListener("drop", (event) => {
  document.body.classList.remove("dropping");
  if (!hasFiles(event)) return;
  event.preventDefault();
  if (sending || $("send-form").hidden) return;
  setFiles([...$("files").files, ...event.dataTransfer.files]);
  status($("files").files.length + " files chosen.");
});

window.addEventListener("beforeunload", (event) => {
  if (sending) event.preventDefault();
});

function showProgress({ file, index, sentBytes, totalBytes }, count) {
  $("progress").value = totalBytes ? sentBytes / totalBytes : index / count;
  $("progress-label").textContent = file ? `Sending ${file} (${index + 1} of ${count})` : "Sent";
}

function busy(on) {
  sending = on;
  $("send").disabled = on;
  $("files").disabled = on;
  $("progress-row").hidden = !on;
}

$("send-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const files = [...$("files").files];
  const title = $("title").hidden ? "" : $("title").value;
  const note = $("note").value;
  const select = $("target");
  const target = select.value;
  const api = client(c.server, c.token);

  if (!files.length) {
    const push = notePush({ title, note }, target);
    if (!push) {
      status("Choose a file or write a note.", "error");
      $("files").focus();
      return;
    }
    busy(true);
    status("Sending…");
    try {
      await api.send(push, crypto.randomUUID());
      await saveTarget(ext, target);
      $("send-form").reset();
      select.value = target;
      status("Sent the note to " + targetName(select) + ".", "ok");
    } catch (error) {
      await failed(error);
    } finally {
      busy(false);
    }
    return;
  }

  busy(true);
  status("");
  try {
    await sendFiles(api, files, { title, note, target }, (p) => showProgress(p, files.length));
    await saveTarget(ext, target);
    $("send-form").reset();
    select.value = target;
    const what = files.length === 1 ? files[0].name : files.length + " files";
    status("Sent " + what + " to " + targetName(select) + ".", "ok");
  } catch (error) {
    // Keep only the files that were not sent, so Send tries those again.
    if (Number.isInteger(error.index)) {
      setFiles(files.slice(error.index));
      if (error.index > 0) {
        $("title").value = "";
        $("note").value = "";
      }
    }
    await failed(error);
  } finally {
    busy(false);
  }
});

async function failed(error) {
  const where = error.file ? error.file + ": " : "";
  status(where + errorMessage(error), "error");
  if (error.disconnected) {
    await forget(ext, c.server);
    $("send-form").hidden = true;
    $("not-connected").hidden = false;
  }
}

/** Shows the title field only when the server keeps titles. */
function showTitle(on) {
  $("title-label").hidden = !on;
  $("title").hidden = !on;
  if (!on) $("title").value = "";
  $("note-help").textContent = on
    ? "Optional when you send files. The title and note go with the first file."
    : "Optional when you send files. The note goes with the first file.";
}

async function start() {
  c = await connection(ext);
  if (!c) {
    $("not-connected").hidden = false;
    return;
  }
  $("send-form").hidden = false;
  showTitle(await pushTitles(ext, showTitle));
  try {
    await fillTargets(ext, c, $("target"));
  } catch (error) {
    await failed(error);
  }
}

start();
