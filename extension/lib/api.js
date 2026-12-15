// The Selfpush server API, as this browser uses it once it is a device.
// Nothing here touches browser APIs, so it runs under Node's test runner too.

/** A failed request, with the server's error code when it sent one. */
export class ApiError extends Error {
  constructor(status, code, message) {
    super(message);
    this.status = status;
    this.code = code;
  }

  /** True when this browser's credential no longer works: it has to connect again. */
  get disconnected() {
    return this.code === "DEVICE_REVOKED" || (this.status === 401 && this.code === "UNAUTHENTICATED");
  }
}

/** Messages for the user, by the server's error code. */
const MESSAGES = {
  NOT_CONNECTED: "This browser is not connected to Selfpush yet. Open the settings to connect it.",
  DEVICE_REVOKED: "This browser was removed from your account. Connect it again.",
  UNAUTHENTICATED: "This browser is no longer connected. Connect it again.",
  ACCOUNT_DISABLED: "Your account is disabled. Ask your administrator.",
  RATE_LIMITED: "Too many pushes at once. Wait a moment and try again.",
  TOO_MANY_UPLOADS: "Too many files are still being sent. Wait a few minutes and try again.",
  FILE_UNREADABLE: "The browser could not read this file. It may be too large, or it was moved or deleted.",
  UPLOAD_EXPIRED: "The file took too long to send. Try again.",
  CHECKSUM_MISMATCH: "The file changed while it was sent. Try again.",
  STORAGE_FAILED: "Your Selfpush server could not store the file. Ask your administrator.",
  ENROLLMENT_INVALID: "This key is not valid. Check it, or create a new one on the Devices page.",
  ENROLLMENT_EXPIRED: "This key expired. Create a new one on the Devices page.",
  ENROLLMENT_CANCELLED: "This key was cancelled. Create a new one on the Devices page.",
  ENROLLMENT_USED: "This key was already used. Create a new one on the Devices page.",
  INVALID_RECIPIENT: "That device is no longer on your account. Choose another one.",
  PAIRING_MAILBOX_FULL: "Too many pairing messages are waiting. Wait 10 minutes and try again.",
  RECIPIENT_UNAVAILABLE: "That device is no longer on your account, or it has no encryption keys.",
  CRYPTO_NOT_READY: "This browser has no encryption keys yet. Pair it with your phone first.",
};

export function errorMessage(error) {
  if (error?.name === "E2eeError") return error.message;
  if (error instanceof ApiError) return MESSAGES[error.code] ?? error.message ?? "The server refused the request.";
  return "Could not reach your Selfpush server. Check your connection.";
}

/**
 * The server's origin from what the user typed: "push.example.com" or a full
 * address. HTTPS only, except on this computer, as the server itself requires.
 * Returns null when it is not a usable address.
 */
export function serverOrigin(input) {
  let text = String(input ?? "").trim();
  if (!text) return null;
  if (!/^[a-z][a-z0-9+.-]*:\/\//i.test(text)) text = "https://" + text;
  let url;
  try {
    url = new URL(text);
  } catch {
    return null;
  }
  const local = url.hostname === "localhost" || url.hostname === "127.0.0.1";
  if (url.protocol !== "https:" && !(url.protocol === "http:" && local)) return null;
  if (url.username || url.password) return null;
  return url.origin;
}

/**
 * Reads what the Devices page offers: the "Open in the Selfpush app" link
 * (selfpush://enroll?key=…&server=…), or just the key. Returns the key and
 * the server, when the link names one.
 */
export function parseEnrollment(input) {
  const text = String(input ?? "").trim();
  if (/^selfpush:/i.test(text)) {
    try {
      const url = new URL(text);
      const key = url.searchParams.get("key")?.trim() ?? "";
      return { key, server: serverOrigin(url.searchParams.get("server")) };
    } catch {
      return { key: "", server: null };
    }
  }
  return { key: text, server: null };
}

/** A client for one server. [fetchImpl] is injectable for tests. */
export function client(server, token, fetchImpl = globalThis.fetch.bind(globalThis)) {
  async function call(method, path, body, headers = {}) {
    // File content goes as it is; everything else as JSON.
    const raw = body instanceof ArrayBuffer || ArrayBuffer.isView(body) || (typeof Blob !== "undefined" && body instanceof Blob);
    let response;
    try {
      response = await fetchImpl(server + path, {
        method,
        headers: {
          Accept: "application/json",
          ...(body === undefined ? {} : { "Content-Type": raw ? "application/octet-stream" : "application/json" }),
          ...(token ? { Authorization: "Bearer " + token } : {}),
          ...headers,
        },
        body: body === undefined || raw ? body : JSON.stringify(body),
        credentials: "omit",
        cache: "no-store",
      });
    } catch (cause) {
      throw new ApiError(0, "NETWORK", cause?.message ?? "network error");
    }
    const data = await response.json().catch(() => null);
    if (!response.ok) {
      throw new ApiError(response.status, data?.error?.code ?? "", data?.error?.message ?? `HTTP ${response.status}`);
    }
    return data;
  }

  return {
    /** Turns an enrollment key into this browser's device credential. */
    exchange: (key, name) => call("POST", "/api/v1/enrollments/exchange", { key, name }),
    /** Who this credential belongs to, and server settings such as push_titles. */
    me: () => call("GET", "/api/v1/me"),
    /** The account's devices; the one for this browser is marked current. */
    devices: async () => (await call("GET", "/api/v1/devices")).devices ?? [],
    /** Sends one push; [idempotencyKey] makes a retry of the same send safe. */
    send: (push, idempotencyKey) => call("POST", "/api/v1/pushes", push, { "Idempotency-Key": idempotencyKey }),
    /** Reserves room for one file: { id, state, expires_at, content_url }. Code FILE_TOO_LARGE when it is over the limit. */
    reserveUpload: (fileName, mediaType, size) =>
      call("POST", "/api/v1/uploads", { file_name: fileName, media_type: mediaType, size }),
    /** Sends the file's bytes to a reserved upload. */
    uploadContent: (id, bytes) => call("PUT", "/api/v1/uploads/" + encodeURIComponent(id) + "/content", bytes),
    /** Confirms the upload with the SHA-256 of its bytes, in lowercase hex. */
    completeUpload: (id, sha256) =>
      call("POST", "/api/v1/uploads/" + encodeURIComponent(id) + "/completion", { sha256 }),
    /** Removes this browser from the account. */
    revoke: (deviceId) => call("DELETE", "/api/v1/devices/" + encodeURIComponent(deviceId)),
    /** The newest pushes this browser sent or received, and the event cursor to follow from. */
    pushes: (limit) => call("GET", "/api/v1/pushes?limit=" + limit),
    /** Changes since [cursor]: { events, cursor, has_more }. Code CURSOR_EXPIRED when it is too old. */
    events: (cursor) => call("GET", "/api/v1/events?cursor=" + cursor),
    /** One push. Reading it as a recipient tells the sender it was delivered. */
    push: (id) => call("GET", "/api/v1/pushes/" + encodeURIComponent(id)),

    // End-to-end encryption. Bodies, keys, IDs and signatures are unpadded base64url.

    /** { server_instance_id, devices: [{ id, name, encryption_public_key?, signing_public_key?, vouches }] }. */
    roster: () => call("GET", "/api/v1/crypto/roster"),
    /** Registers this browser's public keys, once. */
    registerKeys: (deviceId, encryption, signing) =>
      call("PUT", "/api/v1/devices/" + encodeURIComponent(deviceId) + "/crypto-keys", {
        encryption_public_key: encryption,
        signing_public_key: signing,
      }),
    /** Stores this browser's vouch for [subject]. */
    vouch: (subject, signature) => call("PUT", "/api/v1/crypto/vouches/" + encodeURIComponent(subject), { signature }),
    sendPairingMessage: (to, body) => call("POST", "/api/v1/crypto/pairing-messages", { to, body }),
    /** Takes the waiting pairing messages: [{ from, body }]. The server deletes them. */
    takePairingMessages: async () => (await call("GET", "/api/v1/crypto/pairing-messages")).messages ?? [],
    sendEnvelopes: (messageId, expiresAt, envelopes) =>
      call("POST", "/api/v1/crypto/envelopes", { message_id: messageId, expires_at: expiresAt, envelopes }),
    /** Waiting envelopes: [{ id, from, message_id, expires_at, body }], oldest first. */
    envelopes: async () => (await call("GET", "/api/v1/crypto/envelopes")).envelopes ?? [],
    acknowledge: (id) => call("DELETE", "/api/v1/crypto/envelopes/" + encodeURIComponent(id)),
  };
}
