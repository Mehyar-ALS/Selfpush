// The WebExtension API in either browser: Firefox has `browser`, Chrome and
// other Chromium browsers `chrome`. Both return promises in Manifest V3.
export const ext = globalThis.browser ?? globalThis.chrome;

/** The browser's name for the default device name, such as "Chrome" or "Firefox". */
export function browserName(nav = globalThis.navigator) {
  const brands = nav?.userAgentData?.brands?.map((b) => b.brand) ?? [];
  const named = brands.find((b) => !/not.?a.?brand|^chromium$/i.test(b));
  if (named) return named.replace(/^Google /, "").replace(/^Microsoft /, "");
  if (brands.length) return "Chromium";
  return /Firefox\//.test(nav?.userAgent ?? "") ? "Firefox" : "Browser";
}
