// Chrome only: the background service worker has no page to copy from, so it
// opens this hidden document to put a code on the clipboard. The document has
// no focus, so the Clipboard API refuses; the older copy command still works.

import { ext } from "./lib/browser.js";

ext.runtime.onMessage.addListener((message, _sender, reply) => {
  if (message?.to !== "offscreen") return false;
  const field = document.createElement("textarea");
  field.value = message.copy;
  document.body.append(field);
  field.select();
  const copied = document.execCommand("copy");
  field.remove();
  reply(copied);
  return false;
});
