# T7: Encrypted device-to-device payloads

**Status:** The owner reviewed and approved this scope and protocol direction.
Implementation is in progress. Do not send sensitive content until pairing,
encryption, relay, and acceptance tests pass.

## Scope and threat model

T7 is supported for every account on the server (owner decision,
2026-12-03, `docs/adr/0001-e2ee-for-every-account.md`). Users trust the
server and its operator. It protects only mirrored notifications and
notification actions (T8/T9) and shared SMS messages (T12) against read access
to a database, log, or storage-disk copy, including access by a hosting
provider.

Shared files, links, and notes are not end-to-end encrypted. They use TLS in
transit, remain server-readable, and stay available in the server's web
interface. This is the owner's decision (2026-12-02): that content is not
sensitive enough to justify E2EE.

The project does not provide backup or restore. Shared data is disposable. If
the server's data is lost or wiped, devices re-enroll and pair again; nothing
is recovered. This is a confidentiality design, not an integrity
guarantee for server state: a party able to roll back or rewrite the live
database is outside the threat model. Plaintext and decryption keys must never
be sent to or stored by the server.

Each account pairs only its own devices, and accounts never send to each
other. The earlier rule that disabled encrypted endpoints unless exactly one
account was enabled is withdrawn: QR pairing does not rely on the server, so
the rule only kept other users from the same protection. Removing it from the
server and app is still to be done.

TLS remains required. A live server can still observe routing metadata,
withhold, reorder, or replay ciphertext, and deny service. The Android app must
detect altered envelopes and reject duplicate or stale messages; the server's
active-device state is trusted for revocation in this phase. This draft does
not protect browser code served by the server, a compromised Android OS or
unlocked device, or data already decrypted on a device. Account disable blocks
encrypted API use and cancels pending envelopes; re-enable requires a fresh
roster check.

T7 pairing and payload encryption are Android-to-Android only. The web client
cannot create or read these payloads. T8/T9 web notification and remote-action
views must remain disabled for encrypted content until a separate reviewed
browser-crypto design exists. They must not fall back to plaintext.

## Pairing and identity model

1. A device completes the existing enrollment flow and receives its own
   server/device identity and bearer credential. Enrollment alone does not
   establish a cryptographic identity.
2. The Android app creates distinct encryption and signing key pairs. Public
   keys are registered on the server for discovery and a `crypto_ready` device
   status; registration is write-once per device ID and the server's copy is
   only a lookup hint, not proof of identity. Clear registration only in the
   same operation that revokes the device; never replace keys under an active
   ID.
   Private material is stored only in app-private storage, encrypted with a
   dedicated Android-Keystore-protected wrapping key. Android backup excludes
   both the wrapped private material and wrapping key.
3. Pairing is a separate, explicit, local QR challenge-response for each
   device pair. The user scans the QR displayed by each physical device. Each
   side proves possession of both private keys: it signs a transcript and
   decrypts a one-time challenge encrypted to its encryption public key. The
   transcript includes the server instance ID, account and device IDs,
   protocol version, fresh nonces, and both devices' full canonical signing
   and encryption public keys. Both screens display the same six-word
   authentication string derived from the transcript; the user compares it
   on both devices before accepting. Challenges expire and are single-use; old
   QR screenshots cannot complete a new pairing. QR data never contains a
   private key or bearer credential. The server generates a random instance
   ID once and stores it with its data. A changed server address does not
   change it; wiping the server data creates a new ID, and devices must
   re-enroll and pair again.
4. Each device pins the peer's device ID, key IDs, public keys, and fingerprint
   locally. Pairing checks that the QR's server instance and account match the
   scanning device's enrollment. A server-provided device list is not proof of
   identity.
5. A new device pairs once, with any paired device, which then vouches for
   it: it signs a statement of the new device's ID and keys, and the other
   devices accept the new device after checking that signature against the
   voucher's accepted key (owner decision 2026-12-03,
   `docs/adr/0002-vouching-for-paired-devices.md`; see "Vouching" below). Every device announces each newly accepted device
   and who paired it. The app must show active devices that are not yet
   paired and the exact recipients before sending; it must never imply that
   an unpaired device received a message.
6. Unknown, changed, or mismatched keys fail closed. Key IDs are the full
   SHA-256 digest of canonical public-key bytes, not library keyset IDs. A key
   change under an existing device ID is a hard error; rotation means revoke,
   re-enroll with a new device ID and new keys, then pair again. Device IDs
   are never reused. A device missing from the authenticated active-device
   list is unavailable and cannot receive new content. An active device with
   `crypto_ready=false` is not a recipient. Never restore trust from an old QR
   without online enrollment, a fresh proof-of-possession exchange, and
   explicit user confirmation.
7. If a device loses its E2EE private keys while its bearer credential still
   works, it must revoke itself; the server clears its crypto registration in
   the same operation. If the credential is also unavailable, tell the user to
   revoke the old device in the web interface. Do not silently leave a dead
   recipient eligible for messages.

The first server slice implements the identity directory. It uses
`PUT /api/v1/devices/{id}/crypto-keys` to accept two unpadded base64url keys:
32 raw bytes for X25519 encryption and 32 raw bytes for Ed25519 signing. A
device can register keys only for itself. Repeating the same keys succeeds;
changing either key returns a conflict. The server deletes the keys in the
same transaction that revokes the device.

`GET /api/v1/crypto/roster` returns the stable server-instance ID and all
active devices for the account. It requires a device bearer credential. (The first server slice also
required exactly one enabled account; that rule is withdrawn, see the threat
model.) Android is the only supported client in this
phase; the server does not identify the client's platform. Devices without
registered keys remain in the roster as not ready. Key IDs are the full
SHA-256 digest of the corresponding 32 raw bytes, encoded as lowercase
hexadecimal. The server stores and returns these public keys only; the roster
does not establish trust. The server instance ID is stored with server data.
Wiping that data creates a new ID, so devices must enroll and pair again.

The request fields are `encryption_public_key` and `signing_public_key`.
Roster devices contain `id`, `name`, `created_at`, and `crypto_ready`; when
keys exist they also contain `encryption_public_key`, `encryption_key_id`,
`signing_public_key`, and `signing_key_id`.

The server checks key encoding and length, not whether the bytes form usable
public keys or match private keys. Android clients must parse each key and
prove private-key possession during pairing before they trust or use it.

## Pairing protocol (version 2)

Implemented in `android/core/crypto/.../Pairing.kt` and tested there. One QR
scan, two messages through the server, and one word comparison pair two
devices: D shows a code, S scans it. Either may be the new device; only S
needs a camera. Version 1 (two scans) was never released and is not
accepted.

Encoding. `fields(v1, v2, ...)` writes each value as a 2-byte big-endian
length followed by its bytes. Strings are UTF-8. Times are 8-byte big-endian
Unix seconds. Every message is `0x02` (version), a kind byte (`0x01` code,
`0x02` hello, `0x03` answer), and `fields(...)`. The QR code holds
`SELFPUSH-PAIR:` followed by the code in unpadded base64url. A parser rejects
trailing or missing bytes, unknown versions, and keys that are not 32 bytes.
Signatures use the `PAIRING_TRANSCRIPT` domain; challenges are HPKE-sealed
with the `PAIRING_CHALLENGE` context. `I` is the server instance ID and `U`
the username of both enrollments. Every label below starts with
`selfpush/e2ee/v2/pairing/` except the words label.

1. D shows `code = fields(I, U, D, De, Ds, nD, exp)` with a 32-byte nonce
   `nD` and `exp = now + 300`.
2. S checks `I`, `U`, that D is not itself, and that the code is current:
   `now <= exp + 120` and `exp - now <= 300 + 120`. A fresh roster must list
   D with exactly `De`, `Ds`. S picks `nS` and a 32-byte challenge `cS`:
   `ctS = HPKE(De, cS, info = fields("scanner-challenge", I, U, D, S, nD, nS, exp))`.
   S signs `fields("hello", I, U, D, De, Ds, S, Se, Ss, nD, nS, exp, SHA256(ctS))`
   and sends D the hello `fields(S, Se, Ss, D, nD, nS, ctS, sigS)`.
3. D accepts the first hello whose `nD` matches its code (each code is used
   at most once, and only before `exp`), addressed to D by the sender the
   server reports. A fresh roster must list S with exactly `Se`, `Ss`. D
   verifies `sigS` and opens `ctS`. It picks `cD`:
   `ctD = HPKE(Se, cD, info = fields("shower-challenge", I, U, D, S, nD, nS, exp))`.
   `T = fields("transcript", I, U, D, De, Ds, S, Se, Ss, nD, nS, exp, SHA256(ctS), SHA256(ctD))`.
   The proof is `rD = SHA256(fields("response", cS, T))`. D signs `T` and
   sends S the answer `fields(D, S, nD, nS, ctD, rD, sigD)`.
4. S matches the answer to its scan (same D, `nD` and `nS`; once; before
   `exp + 120`), rebuilds `T`, verifies `sigD` with the `Ds` it scanned and
   `rD`, and opens `ctD`.
5. Both show six words from the EFF short word list 1:
   `h = SHA256(fields("selfpush/e2ee/v1/pairing/words", T, cS, cD))`, read as
   an unsigned big-endian integer and taken apart in base 1,296, least
   significant digit first (about 62 bits). The user confirms on each device.
   Each then fetches the roster again and accepts the other only if it is
   still active with the same keys.

D's keys reach S in person through the QR code. S's keys reach D through the
server, but `sigS` and `T` bind them: a server that substitutes its own keys
for S's gets D's answer, but S rejects it, because `T` then names other keys
than S's own and `sigD` fails. Only devices holding `De` and `Se` private
keys learn `cS` and `cD`, so matching words prove both took part.

Messages travel through a short-lived mailbox on the server:
`POST /api/v1/crypto/pairing-messages` with `to` and an opaque `body` (at most
2,048 bytes), and `GET` on the same path, which returns and deletes the
messages waiting for the device. Messages expire after 10 minutes; at most 8
wait for a device. Both ends belong to the same account. Pairing devices poll
the mailbox every 2 seconds while their screen is open, and skip leftover
messages meant for an earlier code or scan.

The code and messages carry no secrets: challenges are sealed, and pending
state stays in memory and is dropped when the screen is left. Accepting a
device ID that already has other accepted keys always fails. A device shows
accepted devices whose roster keys changed as untrusted, and accepted
devices missing from the roster as unavailable.

### Vouching

After accepting a device, by pairing or by vouching, a device V publishes a
vouch for it: `sig = Sign(DEVICE_VOUCH, fields("selfpush/e2ee/v1/vouch", I, U, V, N, Ne, Ns))`
with V's signing key, uploaded with `PUT /api/v1/crypto/vouches/{N}`. The
roster lists each device's vouches (`by`, `signature`). The server cannot
create one; it only stores and lists them, and deletes a device's vouches,
given and received, when it is revoked.

On every sync a device repeats, until nothing changes: for each active
device N it has not accepted, if a device it accepted (still listed with the
same keys) vouched for N's listed keys and the signature verifies, accept N
and post a notification naming N and its voucher. It then publishes its own
vouch for every device it accepted. A device accepted earlier with other
keys is never replaced, and a revoked voucher leaves the devices it vouched
for accepted.

## Envelope format (version 1)

Implemented in `android/core/crypto/.../Envelopes.kt` and relayed by
`internal/app/envelopes.go`. Owner decisions (2026-12-03): every send is
all-or-nothing, envelopes wait at most 7 days (`APP_ENVELOPE_RETENTION_DAYS`),
ciphertext is not padded, and an involuntary sign-out deletes decrypted
content with the keys, like a normal sign-out. The first payload is a test
message from the Pair devices screen.

For each recipient R, sender S builds the header
`H = fields(I, U, S, SHA256(Ss), R, SHA256(Re), id, issued, expires)` with a
random 16-byte message ID shared by every recipient of one send, and 8-byte
big-endian Unix times. The payload `fields(type, body)` (type a short
lowercase word, body at most 16 KiB) is HPKE-sealed to `Re` with the
`MESSAGE_PAYLOAD` context and `H` as info. S signs
`fields("selfpush/e2ee/v1/envelope", H, ciphertext)` in the
`MESSAGE_ENVELOPE` domain. The envelope is `0x01 || fields(H's nine values,
ciphertext, signature)`.

R accepts an envelope only if: the header names this server, account,
device and encryption key; the sender and message ID match what the server
listed; the sender is a device R accepted, still active with the same keys,
and its signing key ID matches; the signature verifies; `now <= expires +
120` and `issued <= now + 120`; and the plaintext opens. A repeat of
`(sender, message ID)` is acknowledged without being shown again; R keeps
that record until `expires + 120`. An envelope from a device R has not
accepted yet stays on the server until vouching accepts it or it expires;
any other failure is counted on screen, discarded and acknowledged.

Server API, device credential only:

- `POST /api/v1/crypto/envelopes` with `message_id`, `expires_at` (within the
  retention period) and `envelopes[]` of `to` and `body` (1 to 64 distinct
  other devices, each body at most 32 KiB). Every recipient must be an
  active device of the account with registered keys, or nothing is stored
  (`409 RECIPIENT_UNAVAILABLE`). Repeating the exact same send returns `204`
  without storing it again, even after delivery; the same message ID with
  other bytes is `409 ENVELOPE_CONFLICT`. Recipients get a push with no
  content and a live-stream signal; a lost push only delays delivery until
  their next sync.
- `GET /api/v1/crypto/envelopes` lists the device's unexpired envelopes,
  oldest first; `DELETE /api/v1/crypto/envelopes/{id}` acknowledges one after
  the device stored or rejected it.
- Revoking a device deletes envelopes it sent or would receive; disabling an
  account deletes its devices' pending envelopes, which re-enabling does not
  restore. Expired envelopes are hidden at once and deleted hourly.

## Message contract

- Encrypt separately to every active, locally verified recipient; do not use
  a shared group decryption key. Each recipient gets a randomized
  public-key-encrypted copy of the same versioned payload.
- Candidate encryption primitive: Tink Hybrid Encryption using HPKE
  `DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_AES_256_GCM`. Candidate signature
  primitive: a maintained public-key signature implementation, still to be
  selected and verified for Android compatibility. Hybrid encryption alone
  does not authenticate a sender.
- Use a fixed, generic outer envelope kind; put the specific payload type and
  content inside the encryption. Pad ciphertext to reviewed size buckets if
  traffic analysis of small payloads is in scope.
- Sign a deterministic, versioned envelope containing the stable server
  instance ID, sender and recipient device IDs, sender signing-key ID,
  recipient encryption-key ID, random message ID, issued/expiry times, and
  ciphertext. Verify the signature against the sender key pinned by QR before
  accepting the message. Bind the same routing, key-ID, message-ID, and
  version fields as HPKE context information.
- Domain-separate every signature: pairing transcripts and message envelopes
  have different fixed protocol prefixes. Pairing challenge decryption uses a
  distinct fixed context label; its response is a hash of the challenge and
  transcript, never decrypted bytes. A stored message envelope must fail when
  presented as a pairing challenge.
- Reject duplicates using `(sender_device_id, message_id)` and retain that
  deduplication record through the envelope's expiry plus allowed clock skew.
  The server enforces one global maximum envelope lifetime. After decryption,
  clients enforce the payload type's stricter lifetime and validate issued and
  expiry times against their own clock with a specified skew allowance.
  Message IDs are random and unique per logical send.
- The server stores and routes opaque envelopes in a separate encrypted-
  envelope store and API, never in the existing pushes, event feed, or web
  inbox. It must not index, transform, log, or expose titles, bodies, URLs,
  filenames, or plaintext attachments for this message type. Payload and
  envelope size limits are enforced before storage.
- Enforce idempotency per `(sender_device_id, recipient_device_id, message_id)`:
  retries with the exact same bytes return the original result, while reuse
  with different bytes fails with a conflict. An acknowledgement is sent only
  after a recipient has transactionally stored the decrypted payload and
  deduplication record. A duplicate delivery is acknowledged without showing
  the payload twice.
- An offline sender must not encrypt or upload using a stale recipient roster.
  Queue a local send intent only; after reconnect, refresh active devices and
  show the current verified recipients. If any active device is unpaired,
  unregistered, or has changed keys, the app must explicitly list it and
  require the user to pair or exclude it before sending. Retries of an
  already encrypted envelope reuse the exact same signed envelope and message
  ID; changing recipients creates a new logical send and message ID.
- Revocation stops server delivery and future envelope creation for that
  device under the honest-server-state assumption above. It cancels pending
  envelopes addressed to it and sent by it. Recipients check the current
  authenticated active-device roster before accepting content and reject
  messages from inactive senders. It cannot erase messages, keys, or plaintext
  already downloaded. Devices must refresh the active roster before sending;
  a failure to refresh means no send. A server response that omits a pinned
  device marks it unavailable and blocks sends to it; it does not erase the
  local pin. No old message history is implicitly granted to a newly enrolled
  device.
- Each payload type must define a bounded expiry and server retention period.
  Expired envelopes are rejected by clients and deleted from storage.
  Encrypted attachments are out of scope; files use the existing TLS-only
  path.
- The server deletes each recipient's envelope after that recipient
  acknowledges retrieval or when it expires, whichever comes first. Revoking
  a device cancels its pending envelopes. A disk copy taken while envelopes
  are pending exposes only ciphertext and metadata.

## Key storage, loss, and limitations

- Keep private keys out of logs, API responses, Android backups, and server
  storage.
  Use the Android Keystore only to wrap the app-managed private key material;
  do not claim asymmetric keys are hardware-bound.
- Use a dedicated Keystore wrapping-key alias for E2EE, separate from the
  device-token key. Bind sealed-key purpose and key ID as authenticated
  associated data. A user-initiated sign-out clears E2EE private keys, pins,
  replay state, queued intents, and locally cached decrypted T7 payloads. An
  involuntary `UNAUTHENTICATED`, `DEVICE_REVOKED`, or `ACCOUNT_DISABLED`
  response locks E2EE operations but does not silently destroy keys or
  decrypted history; offer an explicit wipe action. This cannot erase
  plaintext or keys previously copied elsewhere.
- If app data or the wrapping key is lost, the device must re-enroll and pair
  again. No server-side recovery copy exists. History is available only on
  existing devices that still hold the required keys; there is no automatic
  history transfer in T7.
- This design does not provide forward secrecy for stored ciphertext against
  later compromise of a recipient's long-term private key. Key rotation and
  deletion policy need validation before production use.
- If an account is disabled, pending envelopes are cancelled and encrypted
  operations stop. Re-enabling the account does not restore cancelled
  envelopes; devices must refresh the active roster before sending again.
- Server metadata remains visible: device IDs, sender/recipient routing,
  timestamps, generic envelope class, ciphertext length, and delivery state.
  UnifiedPush providers can see the push endpoint, delivery timing, and wake
  signal ID; the push carries no ciphertext or plaintext content. Clients
  fetch ciphertext from the encrypted-envelope API. Do not send plaintext
  notification contents to a push provider.

## Implementation gates before enabling sensitive content

- Confirm Tink's Android artifact/API and HPKE support for the project's
  minimum Android version; pin a reviewed version. Progress (2026-12-03):
  `com.google.crypto.tink:tink:1.24.0`, the artifact and version the
  UnifiedPush connector already brings in (adding `tink-android` beside it
  fails the build with duplicate classes). HPKE goes through `HpkePublicKey` /
  `HpkePrivateKey` with `Variant.NO_PREFIX` and `HybridConfig2026`, so there
  is no global registry and no internal Tink API. Local JVM tests pass. The
  release build and a real-device check are still open.
- Select and verify a maintained signing primitive/API, key encoding, and
  deterministic signature input. Do not treat HPKE context binding as sender
  authentication. Progress: Ed25519 from the same Tink artifact; private keys
  are stored as 32-byte seeds. The signed input is
  `label || 0x00 || message` with labels
  `selfpush/e2ee/v1/sign/pairing-transcript` and
  `selfpush/e2ee/v1/sign/message-envelope`. HPKE info is built the same way
  from `selfpush/e2ee/v1/hpke/pairing-challenge` and
  `selfpush/e2ee/v1/hpke/message-payload`. The byte-exact transcript and
  envelope encodings are still to be specified.
- Specify a byte-exact envelope encoding and test it across Android and the
  Go relay boundary. Pin the Tink output prefix/wire representation explicitly
  and do not conflate library keyset IDs with protocol key IDs. The Go server
  must treat the envelope as opaque.
- Specify the server-instance ID and authenticated public-key
  registration/discovery. A server key that differs from a local pin is a
  hard failure, never an automatic key update.
- Threat-review QR challenge-response and nonce expiry, N-device pairwise
  trust, server data wipe, revocation and key-loss flows, offline queue
  behavior, bounded deduplication, receive/ack transaction ordering, local key
  wrapping, sign-out, account disable, and all failure paths.
- Use a separate table/API from the existing push/event feed, with unique
  sender/recipient/message IDs and payload-hash-checked idempotency.
- Verify server payload limits, retention, logs, and errors do not
  expose plaintext. Do not enable sensitive notifications or remote actions
  until the review and implementation tests pass.

## Implementation gates

- Specify the human-verifiable two-way QR flow, including a short comparison
  code on both devices, domain-separated pairing signatures, and a pairing
  challenge context that cannot decrypt a message envelope.
- Hide payload type consistently: use one server-wide maximum envelope
  lifetime, with stricter payload-specific checks only after client
  decryption. Keep payload type out of visible metadata.
- Remove the single-enabled-account gate from the identity registration and
  roster endpoints and from the app (ADR 0001).
- Keep public-key registration write-once per device ID and clear it only
  while revoking the device. Fail closed if Keystore wrapping is unavailable, and
  define key accessibility before and after the first device unlock.
- Define how stale or lost E2EE keys are surfaced when bearer credentials are
  unavailable, and how the server's `crypto_ready` state expires or is cleared.
- Define atomic multi-recipient submission, same-byte retry behavior after a
  roster change, terminal rejection, and sender-visible delivery status.
- Define bounded replay-state pruning that remains safe after device clock
  rollback; wall-clock expiry checks alone are insufficient.
- Specify that UnifiedPush carries only a content-free wake signal and that
  clients fetch ciphertext from the encrypted-envelope API.

## Sources

- Google Tink Hybrid Encryption: https://developers.google.com/tink/hybrid
  (recommends HPKE for most use cases and explicitly warns that hybrid
  encryption provides privacy, not authenticity).
- Google Tink Java project: https://github.com/tink-crypto/tink-java
- Tink Java v1.24.0 release notes: https://github.com/tink-crypto/tink-java/releases/tag/v1.24.0
- Android Keystore: https://developer.android.com/privacy-and-security/keystore
- RFC 9180, Hybrid Public Key Encryption: https://www.rfc-editor.org/rfc/rfc9180.html
- UnifiedPush metadata behavior: `internal/app/outbox.go`; provider endpoints
  and push IDs are not encrypted by this T7 design.
- Existing Android enrollment and token storage patterns:
  `tasks/android-plan.md`, section 10; `android/core/data/.../TokenCipher.kt`.
