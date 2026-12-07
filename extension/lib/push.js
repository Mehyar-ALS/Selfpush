// Turns what the user picked in the browser into a push the server accepts.

// The server's limits (server/src/web/inbox.rs).
export const MAX_TITLE = 200;
export const MAX_BODY = 10000;
export const MAX_URL = 2048;

/** Only web pages can be sent as links; about:, file: and the like cannot. */
export function isWebAddress(url) {
  try {
    const parsed = new URL(url);
    return (parsed.protocol === "https:" || parsed.protocol === "http:") && Boolean(parsed.hostname) && url.length <= MAX_URL;
  } catch {
    return false;
  }
}

/** Shortens text to [max] characters (code points), marking the cut. */
export function clip(text, max) {
  const chars = Array.from(String(text ?? "").trim());
  if (chars.length <= max) return chars.join("");
  return chars.slice(0, max - 1).join("").trimEnd() + "…";
}

/** Who gets it: every other device, or the one chosen. */
function recipients(target) {
  return target && target !== "all" ? { device_ids: [target] } : { all_devices: true };
}

/** A page or link, with an optional note. Returns null when the address can't be sent. */
export function linkPush({ url, title, note }, target) {
  if (!isWebAddress(url)) return null;
  return { type: "link", url, title: clip(title, MAX_TITLE), body: clip(note, MAX_BODY), ...recipients(target) };
}

/** Selected text, titled with the page and followed by its address so it can be traced back. */
export function selectionPush({ text, pageTitle, pageUrl }, target) {
  const source = isWebAddress(pageUrl) ? "\n\n" + pageUrl : "";
  const body = clip(text, MAX_BODY - Array.from(source).length) + source;
  if (!String(text ?? "").trim()) return null;
  return { type: "note", title: clip(pageTitle, MAX_TITLE), body, ...recipients(target) };
}
