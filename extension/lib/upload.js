// Sends files as pushes, the way the Android app does: one push per file, with
// the title and note on the first. Each file goes in the server's three upload
// steps (reserve, send the bytes, confirm the SHA-256) and then as a file push.
// Nothing here touches browser APIs, so it runs under Node's test runner too.

import { ApiError } from "./api.js";
import { filePush } from "./push.js";

const RETRIES = 5;
const RETRY_MS = 2000;

/** Waits and tries again while the server says too many requests came at once. */
async function patiently(step, sleep) {
  for (let attempt = 0; ; attempt++) {
    try {
      return await step();
    } catch (error) {
      if (!(error instanceof ApiError && error.code === "RATE_LIMITED") || attempt >= RETRIES) throw error;
      await sleep(RETRY_MS);
    }
  }
}

async function sha256Hex(bytes) {
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
  return Array.from(digest, (b) => b.toString(16).padStart(2, "0")).join("");
}

/**
 * Sends [files] (File or Blob objects with a name) to [target] through [api],
 * a client from api.js. [onProgress] gets ({ file, index, sentBytes,
 * totalBytes }) before each file and once at the end. A failure throws with
 * [error.file] set to the name of the file that was not sent; the files
 * before it are sent.
 */
export async function sendFiles(api, files, { title = "", note = "", target = "all" } = {}, onProgress = () => {}, sleep = (ms) => new Promise((r) => setTimeout(r, ms))) {
  const totalBytes = files.reduce((sum, f) => sum + f.size, 0);
  let sentBytes = 0;
  for (const [index, file] of files.entries()) {
    onProgress({ file: file.name, index, sentBytes, totalBytes });
    try {
      const upload = await patiently(
        () => api.reserveUpload(file.name || "file", file.type || "application/octet-stream", file.size),
        sleep,
      );
      const bytes = await file.arrayBuffer().catch(() => {
        throw new ApiError(0, "FILE_UNREADABLE", "The browser could not read this file.");
      });
      await api.uploadContent(upload.id, bytes);
      await api.completeUpload(upload.id, await sha256Hex(bytes));
      const first = index === 0;
      const push = filePush({ uploadId: upload.id, title: first ? title : "", note: first ? note : "" }, target);
      // The same key on every try, so a retry can't send the file twice.
      const key = crypto.randomUUID();
      await patiently(() => api.send(push, key), sleep);
    } catch (error) {
      error.file = file.name;
      error.index = index;
      throw error;
    }
    sentBytes += file.size;
  }
  onProgress({ file: null, index: files.length, sentBytes, totalBytes });
}
