# Proposed implementation backlog

The T0 deployment foundation is complete, including the container smoke test
in GitHub Actions (Docker is unavailable on the development host). Task status
is recorded on each task below. See `../README.md` for the current runnable
surface and `../docs/reference.md` for implementation behavior.
The Android implementation follows the product decisions and T-tasks below.

Paths below are proposed except where the T0 implementation now exists.
Each task should stay within approximately five implementation/test files;
split it before starting if generated scaffolding or the chosen framework
would make it larger. Select real test/build commands when the stack is approved.
For each task, run the focused tests described below and build affected clients.

## Product decisions (owner, 2026-12-03)

Terms are defined in `../GLOSSARY.md`; the encryption decisions are in
`../docs/adr/`.

- Selfpush is a small multi-user server for a trusted circle. Accounts are
  created by the admin or allowed through Authelia; there is no open sign-up.
  Accounts are fully separate and never send to each other. Users trust the
  server and its operator.
- Clients: the Android app and the website. The website is the account's view,
  never a device. A Chromium and Firefox extension comes later as a full
  device (T10).
- Admin pages show accounts only (name, status, linked logins, device count,
  device revocation), never items or content. Disabling an account stops
  sign-in and every device and keeps the data; deleting it revokes the
  devices and wipes its items and files. A per-account total-storage cap is
  set in Docker Compose, off by default.
- Notes, links and files stay readable by the server, and the website says so
  plainly. Their retention is set in Docker Compose only (no admin settings
  page). Expiry or deletion removes an item from the server only: each device
  keeps its local history, marked as expired, until the user clears it on that
  device (per item, or all with **Clear history**). Sign-out still wipes the
  device.
- Encryption (T7) works for every account (ADR 0001). Pairing scans once: the
  new device's code is scanned and the reply travels through the server, then
  both devices show the six words. A device pairs once and is vouched for to
  all other paired devices (ADR 0002). T9 actions may come from any paired
  device.
- Delivery: use a UnifiedPush distributor when one is installed, otherwise a
  connection built into Selfpush (no separate app needed); T1 checks battery
  use and reliability on real phones. Later, a second APK delivers through
  Firebase instead.
- Distribution: signed APKs on GitHub Releases only.

Milestones:
1. **1.0**: T3-T6b and T11 (including automation tokens), sharing several
   files at once, and T1 proven on real phones.
2. **1.1**: T7 (one-scan pairing and vouching) and T8, with T2 before T8.
3. **1.2**: T12 (feasibility research first) and T9.
4. **Later**: T10 (browser extension: sends, receives, opens arriving links
   automatically, Web Push, pairing, mirrored content) and the Firebase APK.

## Known bugs

- [x] Fixed the unreadable **Sign in with Authelia** and **Try again** link
  buttons: the generic link color was overriding the button text color.

## Small ideas (owner, 2026-12-06)

- [x] Drop the opened state: received is the last delivery state. The app no
  longer shows Unread or reports opens, and the server drops `opened_at`
  (schema migration; older apps get 404 and drop the report).
- [x] Pushes before the first unlock after a reboot (built-in connection
  only). Built: `LockedBoot` keeps the sealed credential in device-protected
  storage, the connection starts at `LOCKED_BOOT_COMPLETED`, asks
  `GET /api/v1/devices/{id}/waiting` on each live hint and shows "N pushes
  waiting for this phone" without fetching; at the unlock it switches to the
  full connection. The owner checked v0.9.0 on the Pixel (2026-12-07).
- [x] Trim the web Admin tab: the owner reviews the server details moved there
  in v0.7.0 and removes what is not needed. Done 2026-12-07 (v0.10.0): the
  Server card keeps Build and Privacy, and the Compose settings read in plain
  words, grouped by Sign-in, Files and messages, and Server.
- [x] Revoke a device on the web with one click, without an Actions menu, and
  drop the sidebar's device list (owner, 2026-12-07; v0.10.0).
- [x] Passwords from 8 characters, and an **Account** page (`/account`, the
  username in the top bar) to change your own password with the current one;
  other browser sessions end, devices keep working (owner, 2026-12-07). The
  production server moved from Authelia to local sign-in the same day.
- [x] Show each device's mirror, receive and SMS settings on the web Devices
  tab. The app reports a summary (mirroring on and app count, receiving
  mirrored, SMS shared) with `PUT /api/v1/devices/{id}/settings`; the server
  stores it in `devices.settings` (schema migration). Devices on older apps
  show "Not reported yet". Checked on the Pixel with v0.9.0 (2026-12-07).
- [x] Let automation tokens send files, not only notes and links. A token now
  uses the upload endpoints (its uploads are its own, uploader
  `automation:<token id>`) and sends file pushes; it still cannot download.
- [x] Remove the browser-tool log committed by mistake in v0.6.0
  (`.playwright-mcp/page-…yml`) and add `.playwright-mcp/` to `.gitignore`.
- [x] Send from inside the Android app (owner, 2026-12-07). The inbox has a
  **Send** button that opens **New push**: a To menu (all devices or one), an
  optional title, a note or link, and **Photos** / **Files** to attach any
  number of files. It queues through the outbox like a share (one push per
  file, the text with the first) and asks before discarding a draft.

## T0: Start the application with Docker Compose

- [x] Complete

Result: Go HTTP startup/shutdown, embedded status page, validated settings,
SQLite schema initialization, persistent attachment storage, container
healthcheck, non-root image, Compose, and GHCR publishing after CI checks.
Image publication follows pushes to `main`; the operator applies container
updates manually. Local Go checks cover restart persistence and invalid
configuration. The `Container smoke test` job (`scripts/container-smoke.sh`)
validates Compose, starts a fresh container, and checks that recreating it
keeps the data; it has passed on every `Server` workflow run on `main`,
most recently run 45998362109 for 728cb31. Authentication, content routes, and
secret-file settings shipped in later tasks.

Description: Establish the agreed Go HTTP application, embedded server-rendered
HTML/CSS/JavaScript, SQLite, and local attachment volume. No Angular or separate
frontend build/runtime service. This foundation does not enable public access
before authentication is implemented.

Acceptance:
- Default Compose runs the application with persistent storage and no required
  Authelia, external database, queue, or frontend service.
- Compose owns startup settings and secret-file references; invalid settings
  fail explicitly without authentication fallback.
- Document existing reverse-proxy/TLS requirements and separate optional
  Authelia and push-distributor services.
- The display name ("Selfpush") is set once in Go and once in
  `.env` for Compose. Renaming it changes no API path, cookie, table, volume,
  or storage path.

Verification: Fresh Compose startup, invalid-config and missing-secret checks,
and container recreation preserving database/settings/attachment fixtures.

Dependencies: None.
Likely files: proposed Go entry point, container build, Compose example,
embedded web shell, startup tests.
Scope: Medium; split generated scaffolding if necessary.

## T1: Prove background delivery

- [x] Complete (the remaining device matrix was closed on 2026-12-15; see Open validation)

Description: Create a disposable Android transport spike against a minimal relay.
Compare self-hosted UnifiedPush with optional FCM only if that dependency is
accepted. Include the fetch-after-wake path rather than testing push receipt alone.
The disposable receiver and token-protected in-memory relay are in
`../spikes/android-delivery/`. The website also offers a synthetic-only test
page and fixed item; it is not the product inbox. The build currently targets
API 36; API 37 LAN permission behavior remains unverified. Progress: on
2026-11-26 a physical phone received a push sent from the website test page
through a UnifiedPush distributor, woke the app, fetched the synthetic item
from the deployed test server, and showed the notification. Follow-up
checks the same day also delivered and fetched after screen-off, a Wi-Fi/mobile
network change, and a reboot without opening the app. Latency was seconds,
except a couple of minutes for the first push after reboot (accepted). Still
open: sustained Doze (the session was likely too short to enter it), battery
behavior, force-stop behavior, Android 17 LAN permission, recording the
phone's OS/distributor versions, and selecting the initial transport.

Progress (2026-12-05): ntfy is no longer needed. Without a distributor, the
app keeps the server's live stream open in a foreground service (`specialUse`,
silent "Connection" notification, started at boot and after updates) and
offers **Allow background use** (battery optimization exemption); a
distributor still takes over once its address reaches the server (PR #43).
To check on the phones: the matrix below with the built-in connection, with
and without the exemption, and its battery use.

Progress (2026-12-06, v0.7.0): the owner confirmed the Pixel receives pushes
over the built-in connection with the screen off and after a reboot. The web
composer also stays above the phone keyboard (`interactive-widget=resizes-content`).

Acceptance:
- Receive and fetch a test item under Doze, screen-off, reboot, and network changes.
- Record observed latency, battery behavior, and force-stop limitations.
- Select one initial transport and document required distributor/credentials.

Verification: Repeat a scripted device-state matrix on a target physical phone;
include Android 17 LAN permission granted, denied, and revoked. Retain results
with OS/app versions and transport configuration.

Dependencies: None.
Likely files: proposed `spikes/android-delivery` and its result record.
Scope: Medium; keep the disposable spike separate from production clients.

## T2: Prove notification access

- [x] Complete

Done on 2026-12-04 (owner decision): checked on the Galaxy S20 FE, Android 17,
with the test app in `spikes/android-notifications`; results in its README.
Posting, updating, removal reasons, snapshots, dismiss, reply (also a real
SMS), stale actions, revoked access and reboot all behaved as needed. One-time
codes were not redacted on that phone. The Pixel 9 was not run as a listener.

Description: Test opt-in Android notification listening and the available
dismiss/reply actions using controlled notifications.

Acceptance:
- Detect creation, update, and removal after explicit access is granted.
- Show supported reply actions and safely reject expired/missing actions.
- Document behavior for a sensitive notification and denied/revoked access.

Verification: Exercise a controlled test app plus target messaging apps on a
physical phone, including Android 17; record the low-RAM API 29 limitation. Do
not collect personal notification content.

Dependencies: None.
Likely files: proposed `spikes/android-notifications` and its result record.
Scope: Medium.

## Checkpoint: Feasibility

## Open validation

Closed by the owner on 2026-12-15: there are no planned real-phone checks.
The owner reports anything that does not work, and it is fixed then.

- [x] ~~Complete the sustained-Doze, battery-use and force-stop matrix for T1.~~ Closed.
- [x] ~~Verify Android 17 local-network permission granted, denied and revoked behavior.~~ Closed.
- [x] ~~Record the target OS, app, transport and distributor versions for real-device delivery tests.~~ Closed.
- [x] ~~Finish the remaining T10 distribution checks: Firefox signing/install and Chrome Web Store or self-hosted install.~~ Closed: extensions ship on GitHub releases only.
- [x] ~~Complete the remaining real-phone SMS checks: Copy code, blocked-permission card and Load older.~~ Closed.

## T3a: Sign in with a standalone local account

- [x] Complete

Result: Implemented with automated tests (setup-code bootstrap and reset,
Argon2id, per-user and per-address limits, `__Host-` session cookie with
rotation and idle/absolute expiry, Go cross-origin protection, logout,
disabled mode, v1→v2 migration). OIDC mode followed in T3b.
Verified 2026-11-27 on the deployed HTTPS instance: administrator setup,
sign-out, rejected wrong password, and sign-in.

Description: Implement local username/password web login, operator-only initial
administrator bootstrap/password reset, and protected application sessions.

Acceptance:
- An administrator-created account signs in without Authelia or email; no
  public registration or unauthenticated first-visitor administrator setup.
- Use maintained password hashing, rate-limited login, protected cookies,
  session rotation, CSRF protection, and explicit local logout.
- Compose selects the login mode; local password login is disabled in OIDC
  mode and never activates automatically on provider failure.

Verification: Bootstrap/reset and session tests; denied registration,
invalid-password, brute-force limiting, CSRF, logout, and login-mode tests.

Dependencies: T0, feasibility checkpoint approval.
Likely files: proposed account/session migration, password module, login view,
operator commands, authentication tests.
Scope: Medium; split bootstrap from session handling if needed.

## T3b: Sign in with optional Authelia

- [x] Complete

Result: Implemented with automated tests against an in-process fake
provider: `APP_LOGIN_MODE=oidc` with Authorization Code + PKCE (S256), state,
nonce, RFC 9207 `iss`, pinned asymmetric ID-token algorithms, `at_hash`,
UserInfo subject match, group admission and admin-group sync, single-use
transactions, account creation keyed by `(issuer, sub)`, no password fallback
or setup codes in OIDC mode, provider-outage 503s, key rotation, ignored proxy
identity headers, and local logout. Also includes the self-service part of T3c
linking: in local mode a signed-in user links their own account, then the
operator switches modes and the account and devices carry over. Verified
2026-11-27 against the deployed Authelia (v4.39, `two_factor` policy): linking
the existing local account, switching to `APP_LOGIN_MODE=oidc`, signing in with
Authelia, and the enrolled phone continuing to work.

Description: Add optional Authelia OIDC web login using the existing application
sessions, with explicit admission rules and automatic application-account
creation for allowed, previously unlinked identities.

Acceptance:
- Authorization Code + PKCE login honors the configured Authelia policy, maps
  `(issuer, subject)` to a linked account or creates an allowed application
  account, and sets a protected session.
- Configure the first administrator explicitly; unknown users do not become
  admins or gain access merely by signing in.
- Invalid or replayed login responses fail, and local logout ends the app session.

Verification: Integration test against a real Authelia instance, including
MFA when configured; test issuer, signature, key rotation, audience, expiry,
state, nonce, UserInfo subject, CSRF, spoofed headers, provider outage, and
local logout.

Dependencies: T3a.
Likely files: proposed OIDC configuration, auth module, identity/session
migration, login routes, integration tests.
Scope: Medium; split provider setup from session handling if necessary.

## T3c: Administer accounts and link external identities

- [x] Complete

Result: Deployed 2026-11-29 (0d65e15). Implemented with automated tests. `/admin` lists accounts, shows the
Compose settings read-only with the client secret omitted, and shows the audit
log. Non-administrators get 404. Per account: disable/enable (ends sessions,
cancels keys and invites, devices get `403 ACCOUNT_DISABLED` until enabled),
sign out everywhere, revoke one or all devices, single-use one-hour link
invitations, unlink, and deletion of accounts that never held pushes or
devices. Link invitations prove the identity with a full OIDC transaction bound
to the invite; they create no account or session, never change the
administrator flag, refuse identities owned by another account, and can be
cancelled mid-flow. In local mode administrators create non-administrator
accounts whose owners choose a password with a 24-hour setup code. Web
password resets of used accounts are deliberately absent (operator reset
only), so administrators cannot take over accounts. Codes travel in the URL
fragment and are stored hashed. The audit log (400-day retention) records
administrative changes plus identity events, administrator-flag changes from
Authelia groups, and operator setup/reset codes. Self-service linking from T3b
is unchanged and now audited. Not included: editing retention or upload limits
in the web interface (T11) and granting the administrator flag in local mode.
A local browser check created an account and redeemed its setup link.

Description: Add the minimal authorized admin web interface for local account
management, identity linking, and account/session/device revocation. Include a
verified identity-linking flow for migration before normal OIDC admission.

Acceptance:
- An administrator links an OIDC-verified issuer/subject to an existing account;
  its account ID, data, settings, and device credentials remain unchanged.
- Reject duplicate identity mappings and attempts to merge populated accounts;
  never auto-link by email or elevate an ordinary user to administrator.
- Authorize and audit administration; display Compose-owned settings read-only
  with secrets omitted, and never permit web changes to the login mode.

Verification: Cross-user/non-admin denial, linking-request tampering/replay,
duplicate identity conflicts, and local-to-OIDC migration checks. Confirm an
identity-proof transaction neither creates a duplicate account nor grants a
normal session, and retained device credentials still enforce ownership.

Dependencies: T3b.
Likely files: proposed identity-linking module, admin routes/views, account
administration module, audit migration, administration tests.
Scope: Medium; split linking from general account administration if needed.

## T3: Enroll and revoke a device

- [x] Complete

Progress: Implemented ahead of T3b/T3c at the user's request, for local sign-in
only. Server: single-use 10-minute keys shown as text, QR code, and app link;
atomic exchange for a hashed per-device bearer credential; cancellation,
replacement, cross-user and device-scope checks, revocation, rate limits, and
tests for replay, expiry, cancellation, concurrent redemption, and secret-free
logs. The Android delivery spike enrolls from a link or typed key and stores the
credential encrypted with Android Keystore. Verified 2026-11-27 on a physical
phone against the deployed HTTPS instance: link enrollment, connection check,
delivery fetch with the device credential, and website revocation. Enrollment
works after Authelia sign-in in automated tests, and the enrolled phone kept
working after the deployed switch to Authelia on 2026-11-27. Revocation closes
the device's live connections and cancels its unsent notes since T4 (automated
tests). Remaining: a fresh enrollment in Authelia mode and the browser
extension.

Description: Let a signed-in web user generate a single-use enrollment key,
displayed as text/QR, which Android or the extension exchanges for an individual
revocable device credential.

Acceptance:
- Only an authenticated user generates a key for their own account; it expires
  after 10 minutes and can be cancelled before redemption.
- Atomically consume the key and create one device; reject cancelled, expired,
  concurrent/replayed redemptions and unauthorized key management.
- Revocation blocks subsequent API use and closes active live connections.

Verification: API tests for replay, expiry, cancellation, concurrent redemption,
lost-response recovery, and cross-user access; text/QR Android enrollment in
both web login modes. Check that logs contain no enrollment or device secrets.

Dependencies: T3c.
Likely files: proposed device migration, enrollment and device routes,
web key-generation view, Android onboarding, enrollment tests.
Scope: Medium.

## T4: Send a note through the web inbox

- [x] Complete

Progress: Implemented. Server: `/inbox` page and `/api/v1/pushes` API for
plaintext notes to the sender's own devices; one transaction stores the note,
recipients, event, idempotency key, and outbox rows. The outbox posts an
unencrypted `push_id` hint to each registered UnifiedPush endpoint (SSRF-guarded,
retried for 24 hours), and the device's first fetch marks the note received.
`/api/v1/events` catches up from a cursor (30-day retention, `410` when
expired), and `/api/v1/live` streams change hints to web tabs and devices.
Tests cover concurrent duplicate sends, reused keys with changed input,
foreign-device recipients, catch-up after a restart, cursor expiry, live-stream
closing on revocation and sign-out, delivery retries, and gone endpoints. A
local browser check sent a note in one tab and saw it appear live in another,
with HTML escaped. The Android spike registers its endpoint after enrollment
and shows fetched notes as notifications. Phone test done on 2026-12-05
against the deployed v0.6.0: notes sent from the Pixel 9 reached the Galaxy
S20 FE within seconds, with a notification, while its app was open and as it
reopened. The test found a freeze when a push arrived with the app open,
fixed in `fix(android): stop freezing when a push arrives while the app is open`.

Description: Publish and retrieve owned notes with durable events and replay.

Acceptance:
- One transaction persists recipients, note, event, and outbox work.
- Retried sends create one item; a reused key with changed input is rejected.
- A second web session catches up after disconnect and server restart.
- Recipients are limited to the sender's own devices; a device ID from another
  account is rejected and the API offers no user, friend, or channel targets.

Verification: Integration tests with concurrent duplicate requests and injected
disconnects; confirm cursor expiry requires a snapshot.

Dependencies: T3.
Likely files: proposed inbox migration, inbox API/events module, outbox worker,
web inbox view, integration tests.
Scope: Medium; split event transport if it exceeds the file budget.

## T5: Share a link with Android

- [x] Complete

Description: Build the Android share-target/inbox slice using the selected
transport and the established enrollment API.

Acceptance:
- Enroll and send a URL using the share sheet to a selected owned device.
- Persist an offline send intent and reuse its idempotency key on retry.
- Receive on the phone after wake-up; distinguish stored, received, and opened.

Verification: Phone-to-web and web-to-phone scenarios with offline retries,
reboot, the T1 state matrix, and Android 17 LAN permission handling.

Dependencies: T1, T4.
Likely files: proposed Android share activity, inbox screen, API/local repository,
transport adapter, integration tests.
Scope: Large; split into T5a-T5e below. T5 is complete when all five are done
and the verification above passes on a physical phone.

### T5 breakdown

The production app is a new Gradle project in `android/`. The delivery spike
stays disposable: code moves over by copying and reviewing it, never by
depending on the spike. APKs are built by the operator or by the `Android
app` CI workflow added in T5b.

What the server already provides: device credentials can list the account's
devices (`GET /api/v1/devices`), send (`POST /api/v1/pushes` with an
`Idempotency-Key`), and read their own sent and received pushes
through events. `GET /api/v1/pushes` returns the event cursor used to recover
from `410 CURSOR_EXPIRED`. `all_devices` excludes the sending device, so a
phone with no other devices can still send to the web inbox. Missing: a link
push type and an "opened" state.

Proposed decisions (revisit before starting the affected slice):
- Only the `foss` flavor (UnifiedPush) for now. The `play` flavor and FCM wait
  until FCM is explicitly accepted (T1).
- Gradle modules are added when a slice needs them, not as the full
  Android module boundaries list up front. Start with `:app`,
  `:core:model`, `:core:network`, `:core:database`, and `:core:data`, plus
  convention plugins.
- `compileSdk`/`targetSdk` 37 when the pinned Android Gradle Plugin supports it.
  Otherwise use 36 and record why, as the spike did.
- A link's URL is stored and shown, never fetched by the server (no previews;
  see the server's outbound-URL validation rules).

#### T5a: Link pushes and opened state (server)

- [x] Complete

Result: Deployed 2026-11-29 (01a6b94). Implemented with automated tests as
specified below. Schema version 6
rebuilds `pushes` with foreign keys off, then runs `PRAGMA foreign_key_check`
before committing; a database with dangling rows stays at version 5 and the
server refuses to start. The note idempotency fingerprint is unchanged, so
retries of notes sent before the upgrade still match. Link URLs are stored as
Go re-serializes them (non-ASCII path characters become percent-escaped). A
local two-tab browser check showed a sent link appearing live, escaped, with
`rel="noopener noreferrer nofollow"`. The spike app does not yet show the URL
or call the opened endpoint; the production app does that in T5d.

Acceptance:
- `POST /api/v1/pushes` accepts `type: "link"` with a required `url` (absolute
  `http`/`https` with a host, at most 2048 characters, no credentials in it)
  and an optional title and body. Notes are unchanged. Idempotency
  fingerprints include the type and URL.
- `POST /api/v1/pushes/{id}/opened` lets a recipient device record
  `opened_at` once. Repeat calls succeed without a second event, a
  non-recipient gets 404, and the first call also sets `fetched_at` if it is
  still unset. Recipient JSON gains `opened_at`, and the change emits
  `push.updated`.
- The web inbox can send a link and shows it as a link (only `http`/`https`
  `href`, `rel="noopener noreferrer nofollow"`, escaped text). It shows
  Opened next to Received by device.

Verification: Go tests for URL validation (schemes, userinfo, length, control
characters), idempotency reuse across note/link, opened idempotency and
authorization, event emission, and a schema migration from the current version.

Files: `store.go` (migration), `inbox.go`, `inbox_http.go`, `web/inbox.html`
and `web/inbox.js`, `inbox_test.go`.

#### T5b: Android project skeleton (A1)

- [x] Complete

Progress: The skeleton is written and `./gradlew build` passes locally (unit
tests, Android Lint with no findings, and debug and R8 release builds).
`.github/workflows/android.yml` runs the same build and publishes the debug
APK as the `selfpush-dev-<commit>` artifact. The debug APK launched
edge-to-edge on API 29 and API 37.2 emulators (top bar and "Nothing here
yet.", no app crash). The root `.gitignore` rule `data/` became `/data/` so
it no longer hides `android/core/data/`. CI is green. Decisions:
- `compileSdk` is Android 37.2 (`release(37) { minorApiLevel = 2 }`) because
  Compose 1.13 requires 37.1 or newer; `targetSdk` 37, `minSdk` 29. AGP 9.5.3,
  Gradle 9.9.3.
- The app ID stays `mby.selfpush`, so release builds will replace the spike's
  release app. Debug builds use `mby.selfpush.dev` ("Selfpush Dev") so they
  install next to the spike's `mby.selfpush.debug`.
- The `:core:*` modules are empty until T5c/T5d add code; Room is not yet
  added. Static checks are Android Lint only; detekt and ktlint are deferred.
- App backup and device transfer are disabled until there is data worth
  backing up deliberately.
- `release.yml` still releases the spike APK.

Acceptance: Android Compose/Material 3, edge-to-edge,
empty Navigation 3 graph, Hilt, version catalog, single `app_name`, and
`applicationId` from one Gradle property), using the modules and flavor above.
A GitHub Actions workflow runs `./gradlew build` for changes under `android/`.

Verification: CI green; app launches edge-to-edge on API 29 and 37 emulators.

#### T5c: Enroll, register push, and handle revocation (A3)

- [x] Complete

Progress: Implemented and checked on an API 37 emulator against a local
server: link and typed-key enrollment, the notification prompt, push
registration (the website shows the endpoint), website revocation and
**Remove this phone** both returning to onboarding with a message. Unit tests
cover key and link parsing, the API client (including `401`), and the
session repository. The CI debug APK passed the same steps on a phone
against the deployed instance, with ntfy as the distributor. Decisions:
- Modules: `:core:model` (key and link parsing), `:core:network` (API client),
  `:core:data` (session, Keystore-sealed credential, endpoint upload through
  WorkManager), `:core:push` (UnifiedPush connector).
- The home screen names the distributor by its app label, for example "Ready.
  Pushes arrive through ntfy."
- The app keeps a SHA-256 hash of the last key that enrolled. When Android
  recreates the activity after process death it replays the task's original
  `selfpush://enroll` link; a spent key is then not filled in again.
- The endpoint upload waits for a validated network (`NetworkType.CONNECTED`).
  Networks that fail Android's connectivity check delay it; on the emulator,
  `settings put global captive_portal_mode 0` works around that.
- Debug builds accept `http://` for private addresses so an emulator can use a
  server on the development machine; release builds accept only HTTPS.


credential, and endpoint registration move into the production app as an
onboarding screen. A `401` from any call clears local secrets and returns to
onboarding. UnifiedPush distributor selection follows the Android architecture
section 6. Notification permission is requested after enrollment.

Verification: Unit tests for key/link parsing and a `401` test against a mock
server; enroll on a phone against the deployed instance, revoke it on the
website, and see the app return to onboarding.

#### T5d: Inbox and sync engine (A4)

- [x] Complete

Progress: Implemented and checked on an API 37 emulator against a local
server: a note and a link sent from the website appear live, post a
notification (Copy, plus Open link for links), and opening one shows the
detail screen and turns the website's status to "Opened on device". With the
server stopped, the inbox shows the saved list under a "Cannot reach the
server" banner. Unit tests cover the sync engine (first sync over several
pages, each push announced once, expired cursor reload, unreachable server,
pushes deleted on the server, queued opens, revocation, signed out) and the
inbox API client. Waiting for the phone test against the deployed instance.
Decisions:
- `:core:database` holds the Room 3 inbox (pushes, recipients, sync state).
  Its schema is exported to `core/database/schemas` for later migrations.
- A push gets a notification only if this phone has not yet fetched it from
  the server, and only once; reloading the list does not announce old pushes.
- Opens are recorded in Room first and sent by a WorkManager job that waits
  for network, so they survive being offline.
- Notifications are also posted while the inbox is on screen, and Android's
  own suggested actions are turned off so they do not duplicate Open link.
- Local unit tests need JDK 21: Robolectric runs Android 37 on the JVM.

Acceptance: Room holds pushes, recipients, and the event cursor. `SyncEngine`
applies `GET /api/v1/events?cursor=` pages and the cursor in one transaction
(applying a page twice changes nothing). `410` rebuilds from
`GET /api/v1/pushes`. A push hint enqueues expedited sync work. The live
stream runs only while the app is visible. New received items post a
notification. Opening one records it with the T5a opened call, and a link
offers Open (browser) and Copy. The inbox works offline from Room.

Verification: SyncEngine tests (duplicate events, cursor expiry, out-of-order
pages, offline hint); manual web-to-phone note and link, then airplane mode
showing cached items.

#### T5e: Share target and outbox (A5)

- [x] Complete

Progress: Implemented and checked on an API 37 emulator against a local
server. Installing over the T5d build migrated the database (version 1 to 2)
and kept the inbox. A link shared with the network off showed as "Sending…"
and reached Laptop exactly once after the network came back. A note sent to
All devices arrived once. A send to a device revoked on the website showed
the server's reason; Try again failed the same way, and Discard removed it
without creating a push. Unit tests cover the outbox engine (stored before
upload, a lost reply resent under the same key arrives once, server trouble
retried with the same key, refusals stop with the server's reason, too-old
sends fail without uploading, revocation forgets unsent pushes) and
shared-text parsing. Waiting for the phone test.
Decisions:
- The outbox lives in the inbox database, so signing out or enrolling again
  clears it, and a successful send stores the push and deletes the outbox row
  in one transaction. A sent push then appears in the inbox as "To …", with
  the recipients the server resolved (All devices lists the devices active at
  send time).
- Opening the app or pulling to refresh resumes waiting sends immediately
  instead of waiting out WorkManager's backoff.
- Retry keeps the same idempotency key. A send not delivered within 6 days
  can only be discarded, because the server keeps idempotency keys for 7.

Acceptance: A `text/plain` share target. A single URL in the shared text
becomes a link (with `EXTRA_SUBJECT` as its title); anything else becomes a
note. A device picker lists the account's other active devices plus All
devices (which reaches the web inbox even with no other devices). The outbox
row and its idempotency key are written before the share screen closes.
`OutboxWorker` drains it with a network constraint: `400`/`422` are
permanent failures, while timeouts, `429`, and `5xx` retry with the same key.
The inbox shows pending, sent, and failed sends and each recipient's
stored, received, and opened state.

Verification: Outbox state-machine and worker tests (retry reuses the key,
timeout stays `SENDING`, permanent errors stop); manual share from Chrome with
the network toggled during the send, confirming one item arrives on the web.

## Checkpoint: Text sharing

- [x] T0, T3a-T3c, and T3-T5 focused tests and builds pass.
- [x] User can enroll, send a link, reconnect, and revoke the phone.
- [x] Retry/delivery indicators remain truthful under transport failure.

## T6: Transfer a file

- [x] Complete

Progress: The server side is done and checked in a local browser; the
Android side is built and unit-tested (see below). Files go through a reserved upload (`POST
/api/v1/uploads`), a streamed `PUT` of the bytes, and a SHA-256 completion,
then a `"type":"file"` push. The web inbox sends one file through the same
form, checks its size before submitting, and lists files with a download
link. A 300,000-byte file sent from the web downloaded with the same SHA-256.
Tests cover the size limit (exact limit accepted, one byte over refused),
short and long bodies, a wrong checksum, interrupted transfers, another
user's upload or download (both 404), range requests, expiry (content
deleted, push kept, `410`), and cleanup of stale reservations and temporary
files without touching attached files.
Decisions:
- Downloads are always `application/octet-stream` with
  `Content-Disposition: attachment`, `nosniff`, and a sandbox CSP, so a file
  can never run as a page on the Selfpush origin. The declared media type is
  kept only as metadata.
- Limits: `APP_UPLOAD_MAX_MB` (100 MiB) and `APP_UPLOAD_RETENTION_DAYS`
  (30 days). A user can hold 16 unfinished uploads, which expire after 24
  hours. At most 4 uploads and 16 downloads run at once.
- A push carries a link or a file, not both. An expired file keeps its push
  and shows as expired.

Android: one file can be shared into Selfpush from any app. The share screen
copies it into the app (only `content://` sources, so another app can't make
it send Selfpush's own private files) and queues it. The outbox then
reserves, uploads, completes and sends it, and survives restarts and
retries; the copy is deleted once the server has it. A received file shows
its name and size and downloads into Downloads through MediaStore, checked
against its size and SHA-256; an expired file says so. The engine and API
tests cover the upload steps, retries, a wrong checksum, an expired
reservation, a refused file, and damaged, short and oversized downloads.
On 2026-11-30 the owner sent files between a physical phone and the
production server (v0.4.0) and they arrived. No hash comparison was recorded.
Known limits:
- Sharing several files at once (`ACTION_SEND_MULTIPLE`): built on 2026-12-05.
  Each file becomes its own push, queued in the order shared; the shared text
  goes with the first. Files that can't be read are left out and counted. To
  check on a phone: share several photos from the gallery, to all devices and
  through a device's direct-share target.
- The phone does not know the server's size limit, so it copies a large
  file before the server refuses it; the outbox then shows the server's
  reason.
- Uploads run as expedited background work, which Android may stop; a
  stopped upload is sent again in full. There is no foreground service yet.
- Downloads run for the app, not the screen (2026-12-05): leaving the
  screen doesn't stop one, and a saved file is remembered (shown with
  **Open**) until it is deleted from Downloads or the phone signs out. A
  download still stops if Android ends the app; there is no foreground
  service for it.
- An upload abandoned after its reservation expires on the server after 24
  hours.

Description: Add a bounded streaming upload and authenticated download path.

Acceptance:
- A completed upload can be attached and downloaded by its intended owner.
- Oversized, interrupted, expired, and cross-user requests fail explicitly.
- Orphaned uploads are reclaimed without deleting live attachments.

Verification: Boundary-size and ownership tests; manually transfer a file
between phone and web and compare its hash.

Dependencies: T5.
Likely files: proposed attachment migration, attachment API/storage module,
Android file-share integration, web attachment view, attachment tests.
Scope: Medium.

## T6b: Show devices as direct share targets

- [x] Complete

Verified 2026-12-03: the owner confirmed on a physical phone that the device
targets appear in the share sheet and send to the chosen device.

Requested by the owner on 2026-11-30, modelled on Pushbullet. Today
Android's share sheet shows one "Selfpush" entry, and the device is chosen
on the next screen. Pushbullet instead puts "All Devices" and each of the
user's devices (for example "Chrome" and "Firefox") in the share sheet's top
row, badged with the app icon, so one tap sends to that device. Selfpush
should do the same, and keep the plain "Selfpush" entry, which opens the
current share screen.

Description: Publish Android sharing shortcuts (Direct Share) for "All
devices" and each other active device of the account.

Acceptance:
- The share sheet's direct-share row offers "All devices" and each other
  device by name, with the Selfpush badge, for everything the share activity
  accepts (text, links, and one file).
- Choosing one sends to that target through the outbox without asking for
  the device again. The share screen still shows what is sent and any error.
- The shortcuts follow the device list: added, renamed, and revoked devices
  update after a sync, and signing out or revoking this phone removes them
  all. A shortcut for a device that no longer exists fails with a clear
  message and never sends to another device.

Notes: minSdk 29 supports the share-target API directly, so no
`androidx.sharetarget` backport is needed. Declare a `<share-target>` with
a Selfpush category in `res/xml/shortcuts.xml` (linked from the launcher
activity's `android.app.shortcuts` meta-data), and publish long-lived
dynamic shortcuts with `ShortcutManagerCompat.setDynamicShortcuts`. The
share intent carries `Intent.EXTRA_SHORTCUT_ID`, which the share activity
maps to the target. Android decides how many targets it shows and in what
order, so give "All devices" the top rank and report shortcut use so the
ones the user picks rank higher.

Implementation: Direct Share shortcuts are published on device sync and removed
on sign-out. Android limits how many shortcuts an app can publish and decides
which appear in the share sheet. A direct share requires the device list to be
verified online; the regular share entry remains available offline.

Verification: On a physical phone, share a photo, a link from Chrome, and
selected text. The device targets appear, and each sends to the right
device. Revoke a device on the website and confirm its shortcut is gone
after the next sync.

Update 2026-12-05 (owner): a device's color is the account's, not each
phone's. Giving the Samsung red makes it red on every signed-in device. The
server stores the color with the device and lists it; a color chosen offline
waits on the phone and is sent at the next sync, and colors chosen before
this change are sent once where the server has none. Other phones pick a
change up at their next sync or when Devices opens. To check on the phones:
change a color on one phone and see it in Devices and in the share sheet on
the other.

Dependencies: T5e, T6.
Likely files: `res/xml/shortcuts.xml`, `AndroidManifest.xml`, a shortcut
publisher in `share/`, `ShareActivity.kt`, `ShareViewModel.kt`, tests.
Scope: Small to medium.

## T7: Establish verified encrypted device pairing

- [x] Complete

Progress:
- T7a (server, d5467f6): device public-key registration and the crypto
  roster.
- T7b (Android device keys): a JVM module `core:crypto` uses Tink 1.24.0
  (`tink`, shared with the UnifiedPush connector) for X25519 HPKE (`DHKEM_X25519_HKDF_SHA256`, HKDF-SHA256,
  AES-256-GCM, raw RFC 9180 output with no Tink prefix) and Ed25519 signatures.
  Signatures and HPKE info carry fixed, distinct domain labels, so a pairing
  signature or challenge can't be used as a message, or the reverse. Tests
  run locally and cover the RFC 7748 and RFC 8032 vectors, key IDs that match
  the server, and wrong-key, wrong-context and tamper failures. The app makes
  the keys once for each enrollment. It seals the private keys with a separate
  Keystore AES-GCM key (alias `selfpush_e2ee_keys`), binding the purpose,
  device ID and key IDs as associated data, and registers the public keys
  during sync. If the server holds other keys for the device, or registered
  keys no longer open, the keys are marked lost for good, and the home screen
  says to remove the device and enroll again. A temporary Keystore failure is
  retried. Removing the device or signing out deletes the sealed keys.
  Deviation: an involuntary sign-out (revoked credential) also deletes them.
  Nothing has been decrypted yet, so there is no history to keep; revisit
  this with T8.
- T7c (Android QR pairing): the one-scan pairing protocol ("Pairing
  protocol"), with JVM tests for the full exchange, expiry and clock skew,
  wrong server, account and device, roster mismatch, substituted keys,
  damaged codes, replay and reuse, and a fixed word vector computed in
  Python. The app adds a Pair phones screen (from the device screen once
  keys are ready). It lists the account's other phones (paired, not paired,
  not ready, keys changed, unavailable), shows the offer and reply QR codes
  (ZXing 3.5.4), and scans with CameraX 1.7.0; the camera permission is
  asked for only when scanning. Pins live in app state, are cleared with the
  session, and can be forgotten. The comparison words come from the EFF
  short word list 1 (CC BY 3.0 US), credited in the source and on the screen.
  Not yet run on phones: verify by pairing two physical phones, then check
  that the words match, that a code from a third phone or an old screenshot
  fails, and that revoking one phone on the website shows it as
  unavailable.
- T7c revised (owner decisions 2026-12-03): pairing now takes one scan.
  One device shows a code, the other scans it, and the two exchange a hello
  and an answer through a short-lived server mailbox before both show the
  six words (protocol version 2). A device pairs once and is then vouched
  for: every device publishes a signed vouch for each device it accepted,
  and accepts devices vouched for by devices it accepted, announcing each
  with a notification (ADR 0002). The single-account rule is removed from
  the server (ADR 0001). Go, JVM crypto and Robolectric repository tests
  cover the exchange, leftover messages, vouch chains, forged vouches and
  changed keys. Not yet run on phones: pair two phones, then enroll a third
  and pair it with one of them; the other should accept it on its next sync
  and show the notification. A new vouch wakes the account's other devices
  with keys (2026-12-05), so they accept the new device at once.
- Checked on 2026-12-03 on two physical phones (Pixel 9 and Galaxy S20 FE,
  dev builds): one-scan pairing completed and each phone accepted the other.
  Vouching to a third device is still to be checked on a device; the owner
  will use the release and dev apps on one phone as two devices.
- T7d (encrypted-envelope relay): the encrypted envelope format;   the server store
  (all-or-nothing sends, same-send retries stored once, 7-day retention via
  `APP_ENVELOPE_RETENTION_DAYS`, cleanup on revoke, expiry and account
  disable, a content-free wake push), and on Android a test message on the
  Pair devices screen plus receiving during sync, with deduplication,
  discarded-envelope count, and a notification. JVM, Go and Robolectric
  tests cover tampering, forged senders, wrong recipients, expiry, repeats,
  and envelopes from a device accepted later. Checked on 2026-12-04 on the
  two phones (dev build 71e9bb4): a test message sent from each phone
  reached the other.
- Next: T8, notification mirroring, on top of the envelopes.

Description: Choose a maintained cryptographic implementation and define the
key lifecycle for sensitive device-to-device content.

Threat model (owner decision, 2026-12-02, revised 2026-12-03 in
`docs/adr/0001-e2ee-for-every-account.md`): a small multi-user server whose
users trust the server and its operator. Protect content against a breached server: a stolen
database or disk, read access to logs, or a hosting provider. A
breached server must never hold plaintext or content keys. Device keys are
verified by QR code during pairing, so the server cannot add an unverified
recipient. Out of scope: an attacker with live control of the server who
serves modified web JavaScript, and a hostile operator. Encryption works for
every account; each account pairs only its own devices.

Encrypted scope (owner decision, 2026-12-02): only mirrored notifications
(T8/T9) and shared SMS (T12), Android to Android. Shared files, links, and notes
stay on TLS only, are server-readable, and remain available in the web
interface. There is no backup or restore; shared data is disposable.

Acceptance:
- Verify device identity out of band and encrypt a payload to authorized devices.
- A revoked device cannot obtain future keys; tampered payloads fail visibly.
- Document key loss and server data wipe (re-enroll and pair again), metadata
  exposure, and the server-served web-client boundary.

Verification: Cross-client test vectors plus wrong-key/tamper/revocation tests.
For the first T7 slice, "cross-client" means Android-to-Android vectors plus
opaque Go-relay round trips; browser crypto is explicitly deferred. Review the
protocol and key storage before enabling sensitive content. See
The encryption decisions and protocol are recorded in ADR 0001 and ADR 0002.

Dependencies: T5.
Likely files: protocol specification, server-instance ID and public-key
registration, isolated encrypted-envelope routes/storage, Android crypto
adapter and QR pairing flow, interoperability tests.
Scope: Medium; protocol review may identify prerequisite work.

## T8: Mirror selected Android notifications

- [x] Complete

Progress:
- Built on 2026-12-04 (branch `feat/t8-mirroring`): a tab bar (Inbox ·
  Mirroring · Devices, a rail on large screens) and colors from the phone's
  theme on Android 12 and newer; the Mirroring tab and app list; a
  notification listener that queues changes and a worker that seals them as
  numbered batches (payload type `notifications`, 24-hour expiry) to every
  paired device; receivers apply batches in order, drop late ones, and show
  each copy in a channel per sending phone until it is removed there or a day
  passes. A snapshot after every reconnect or settings change removes copies
  whose removal was missed; pausing sends an empty one. JVM tests cover the
  filter, batch splitting, ordering and the encrypted send and receive.
- Checked on 2026-12-04 on the Galaxy S20 FE (sending) and the Pixel 9
  (showing), both Android 17: the disclosure opens Android's access page for
  Selfpush, the app list loads, a test notification appeared on the Pixel
  under "From SM-G780F" within seconds, and snoozing it on the Samsung
  removed the Pixel's copy. The Pixel's notification assistant filed the
  copy under Silent › Suggested; Android 17 classifies notifications itself,
  so a copy may not alert even when its channel would.
- Checked on 2026-12-04 with a real SMS: with the Samsung's Messaging app
  (`com.android.messaging`) chosen, an incoming SMS appeared on the Pixel as
  an alerting notification labelled "Messaging · SM-G780F", sender as title
  and message as text. Selfpush's icon stands in because that app isn't on
  the Pixel.
- After rebooting the Pixel, a test notification from the Samsung appeared
  on it within about 9 seconds without opening Selfpush. Copies shown before
  the reboot were gone: Android clears notifications on restart.
- Pausing on the Samsung removed the Pixel's copy within about 4 seconds;
  turning it back on re-sent the active notifications. Copies are posted
  as private with a content-free public version (checked in the
  notification service); the Pixel shows full content on its lock screen
  because it is set to. Mirroring from the Pixel to the Samsung was not run
  (owner decision): both directions use the same code.
- Marked complete on 2026-12-04.

Description: Relay encrypted notification state for apps chosen on the phone.

Decisions (owner, 2026-12-04):
- A phone mirrors to every paired device.
- Only apps on the phone's allowlist, which starts empty. Ongoing and group
  summary notifications are skipped, and so are Selfpush's own; silent ones
  follow the Skip silent notifications switch below.
- Content: app name, title, text (cut at about 2,000 characters) and time; no
  images. The receiver uses the app's icon if that app is installed there,
  otherwise a generic one.
- The receiver shows a real Android notification, in one notification channel
  per sending phone, so each phone can be muted in Android's settings.
- Transient: a mirrored notification exists only while it is active on the
  sending phone, is removed when it is removed there, and leaves no history.
  The server's copy expires after 24 hours.
- Two switches, both off until mirroring is set up: **Pause mirroring** on
  the sending phone, and **Show notifications from my other phones** on each
  receiving phone.
- Screens: the app gets a bottom tab bar, **Inbox · Mirroring · Devices** (a
  rail on large screens; SMS joins in T12). The Mirroring tab has a small
  status card, then **Send from this phone** (Mirror notifications, Apps, Skip
  silent notifications, Send a test notification) and **Show on this phone**
  (Show notifications from my other phones, sound and vibration per phone).
  Mirror notifications is the pause: off keeps the chosen apps and access, no
  timer. The first time it is turned on, a disclosure leads to Android's
  notification access setting. Skip silent notifications is a switch, on by
  default (replacing the fixed rule above); there is no Wi-Fi-only option.
  The app list shows icons, a search field and a switch per app, with apps
  that notified recently first. The test notification posts on this phone
  and travels the real mirroring path.
- Swiping a mirrored notification away hides it on that device only;
  dismissing on the sending phone is T9.
- Secret notifications aren't mirrored; private ones stay hidden on the
  receiver's lock screen. One-time codes arrive as Android redacts them.

Acceptance:
- Access is opt-in and limited by a local allowlist with a pause control.
- Creation/update/removal converges after reconnect using revisions and a snapshot.
- Server storage and logs contain no plaintext mirrored bodies; relay data expires.
- Browser notification views remain disabled for encrypted content until a
  separate reviewed browser-crypto design exists; no plaintext fallback.

Verification: Controlled notification lifecycle tests with reordered/duplicate
events, missed removals, permission revocation, and sensitive content.

Dependencies: T2, T7.
Likely files: proposed Android listener/filters, relay projection module,
web notification view, notification tests.
Scope: Medium.

## T9: Invoke a supported notification action

- [x] Complete

Finding from T2 (2026-12-04): reply actions that open an activity, like the
Galaxy S20 FE's SMS app, are blocked by Android while Selfpush is in the
background, which is when a remote reply arrives. Broadcast and service
actions work. Mark activity actions as unsupported (`PendingIntent.isActivity`)
rather than offering a reply that can't be sent.

Progress:
- Built on 2026-12-04 (branch `feat/t9-actions`): copies carry Dismiss and
  up to two of the source's background buttons (three without Dismiss), with
  an inline reply field where the button takes text. A tap queues a command
  (payload type `notification-action`, 15-minute expiry) for the sending
  phone alone; that phone checks the switch and the age, records the command
  before running it, runs it through its notification listener only if the
  notification and a button with the same title are still there, and answers
  with a result (`notification-result`) that the copy shows in its app-and-
  phone line. A command still running a minute later is answered as unknown
  and never rerun. Android 10 and 11 offer no buttons, as they can't tell
  which ones open a screen. JVM tests cover the item buttons, a command
  running once with its result, late and refused commands, the interrupted
  case and the round trip from a tap to the copy.
- Checked on 2026-12-04, Galaxy S20 FE sending and Pixel 9 showing, both
  Android 17, with the T2 test app's chat chosen for mirroring: the Pixel's
  copy offered Reply and Dismiss; an inline reply typed on the Pixel reached
  the test app on the Samsung within seconds, and the copy then showed the
  app's update ("Replied: …") with its normal app-and-phone line. Dismiss
  cleared the chat on the Samsung (`listener-cancelled`) and the copy left
  the Pixel. The switch turned off on a phone was not tried (covered by the
  JVM tests).

Description: Route a permitted dismiss/reply action back to the originating phone.

Decisions (owner, 2026-12-04):
- A copy offers **Dismiss** and the source notification's own buttons that
  run in the background: text replies and others such as Mark as read,
  Archive or Delete. Buttons that open a screen are left out of the copy.
- Swiping a copy away still hides it only on that device; the **Dismiss**
  button clears the notification on the sending phone, and so everywhere.
- The sending phone has a switch, **Let my other phones reply and dismiss**,
  on by default; when it is off, copies show no buttons and commands are
  refused.
- The copy shows the result: "Sending…", then the source app's own update on
  success, or a short reason on failure ("the notification is gone on
  <phone>"), or "might not have been sent" when the outcome is unknown. No
  command history.
- A command older than 15 minutes when it reaches the sending phone is
  refused, and so is one whose notification or button no longer exists
  there; an update to the notification in between (a new chat message) does
  not stop it.
- Commands travel as a new encrypted payload type through the existing relay;
  each has an id that the sending phone records before running it and never
  runs twice.

Acceptance:
- Only a verified authorized device can invoke the advertised action.
- Bind a command to source notification/revision; reject stale or expired commands.
- Deduplicate execution; after an ambiguous crash report unknown, without
  automatically re-invoking the external action.
- Browser action controls remain disabled for encrypted content until a
  separate reviewed browser-crypto design exists; no plaintext fallback.

Verification: Replay, stale-action, revoked-device, and crash-boundary tests;
confirm UI shows pending/succeeded/failed/unknown correctly.

Dependencies: T8.
Likely files: proposed command migration, command API, Android executor,
web action UI, command tests.
Scope: Medium.

## Checkpoint: Private mirroring

- [x] T6-T9 focused tests and builds pass.
- [x] Pairing/revocation, privacy boundaries, and key loss reviewed.
- [x] Unsupported apps and actions are documented; no full-mirroring guarantee.

## T10: Send the current browser tab

- [x] Complete

Progress (2026-12-07): the owner asked for Firefox first. **T10a** (Firefox,
send only) is built in `extension/`: Manifest V3 for Firefox 128+, no build
step or dependencies. It connects on its settings page with an enrollment key
or the `selfpush://enroll` link (asking for access to that one server), sends
the current page with a note to all devices or one from the toolbar popup,
and a page, link or selection from the right-click menu; Disconnect revokes
the device. The server now skips its cross-origin check for requests with an
`Authorization` header and for the key exchange (`TestExtensionOriginRequests`).
Node unit tests cover the API client, push building and the stored
connection, and the extension's code ran end to end against a local server.
`web-ext lint` (web-ext 8) reports no errors, warnings or notices. Still
open: a check in real Firefox (not installed here), signing for a permanent install (unlisted on addons.mozilla.org,
needs the owner's account), and Chromium.

**T10b** (2026-12-07, add-on 0.2.0, extension only): the add-on receives. It
follows `/api/v1/events` from the cursor it stored at connect (older pushes
are not shown), woken by the `/api/v1/live` stream and a 30-second alarm;
after `CURSOR_EXPIRED` it shows what still waits for it (`fetched_at` empty)
in the newest 50. Each new push from another sender addressed to this browser
is read once (marking it delivered) and shown as a notification; links open
in a background tab (setting, on by default), and a click goes to that tab or
the inbox. Node tests cover the sync, the notification text and the stream
parser; the flow ran end to end against a local server (live hint, one
notification each, sender sees delivered). The owner tried it in real Firefox
on 2026-12-07: notifications and opened links work.

**T10c** (2026-12-07, extension 0.3.0): the same `extension/` folder also runs
in Chrome 121+ and other Chromium browsers: `lib/browser.js` picks `browser`
or `chrome`, the manifest names both `background.scripts` (Firefox) and
`background.service_worker` (Chrome), icons are PNG (Chrome has no SVG
icons), and the default device name follows the browser ("Chrome on Linux").
Ran in Chromium 158 under Playwright against a local server: connect, a link
opened in a tab 310 ms after a phone sent it, notifications, delivered status,
disconnect revokes. That run granted the server access in the manifest, so
Chrome's real access prompt still needs a manual check. `web-ext lint`: 0
errors, 1 expected warning (`service_worker`). Still open: Chrome Web Store or
self-hosted install for Chrome, and AMO signing for Firefox.

**T10d** (2026-12-08, extension 0.4.0): the extension is a paired device
([ADR 0003](../docs/adr/0003-browser-extension-as-a-paired-device.md)). It
runs the Android app's E2EE protocol in WebCrypto, pairs by QR code and
words, accepts vouches, receives shared texts (with **Copy code** and
**Reply**), reads conversations and sends texts through `texts.html`, and
shows mirrored notifications with their actions. This replaces the "browser
views remain disabled" limits in T8 and T9. Node tests cover the crypto, the
pairing, the queue, the payloads and the receiving side (59 tests);
`web-ext lint`: 0 errors. Still open: a check in real Chrome and Firefox with
a phone (pairing, a text with a code, a reply, a mirrored action).

**T10e** (2026-12-09, extension only): the popup also sends a note, and
**Send files…** opens `send.html`, which sends files (one push per file) and
notes. Node tests cover the upload steps and the rate-limit retries (64
tests). Still open: a check in real Firefox and Chrome with a large file and
with several files.

Description: Add a Chromium extension for sending the current URL or selection.
Keep Firefox support a separate compatibility decision.

Acceptance:
- Redeem a web-generated enrollment key, choose a target, and send from
  toolbar/context menu; use the resulting device credential without local or
  Authelia password collection in the extension.
- Resume correctly after worker termination and browser restart.
- Display the browser-closed limitation and request only necessary permissions.

Verification: Extension integration test that terminates the worker between
events, plus send/reconnect checks on the supported browser version.

Dependencies: T4.
Likely files: proposed extension manifest, worker, popup, shared API client,
extension integration tests.
Scope: Medium.

## T11: Harden the deployment

- [x] Complete

Description: Harden the T0 Compose deployment and add persistent operational
settings to the admin web interface. Backup and restore are out of scope
(owner decision, 2026-12-02): shared data is disposable.

Acceptance:
- Standalone and optional-Authelia Compose deployments have TLS/private-network
  instructions, no sample secrets, documented callbacks/provider reachability,
  account linking, operator recovery, and account/session/device revocation.
- Authorized web changes to retention/upload limits persist across restart;
  reject invalid changes and leave Compose-owned startup settings read-only.
- Scoped automation tokens publish a note but cannot read notifications.
- The operations guide states that there is no backup; wiping the data volume
  requires devices to re-enroll (and re-pair when T7 is enabled).

Verification: Fresh-host Compose smoke scenarios in both login modes;
settings persistence/authorization checks and token-scope tests; inspect logs
for credentials and message bodies.

Progress (2026-12-05): automation tokens and the operations guide
(`docs/operations.md`) are built. Per the owner's product decisions of
2026-12-03, retention and upload limits stay in Docker Compose, so the admin
settings pages from the acceptance above are dropped. Tokens are created and
revoked on `/devices`, send notes and links only (every other call and files
get `403 TOKEN_SCOPE`), and their pushes show the token's name. The
fresh-host Compose smoke runs in both login modes now run in CI on every
server change (`scripts/container-smoke.sh`, merged 2026-12-05): each starts a
new stack, checks that mode's login and first-run setup, tries a wrong
password and a cross-site login, and fails if the logs hold the password.

Dependencies: T6.
Likely files: proposed admin settings routes/views, operations guide,
token module, deployment smoke tests.
Scope: Medium; split operational settings and token support if necessary.

## T12: Share SMS across devices

- [x] Complete

Requested by the owner: a phone can enable sharing its SMS messages with other
devices, where the owner can see, read, and interact with them. New messages
should notify the other devices.

Acceptance:
- Sharing is explicitly enabled on the source phone and can be disabled again.
- Authorized devices can access shared SMS messages and interact with them,
  including replying, subject to the source device's available capabilities.
- New incoming messages notify authorized devices.
- Access is limited to authorized devices and can be revoked; sensitive message
  content is protected in transit and storage.

Decisions (owner, 2026-12-04):
- Shared: the whole SMS history and new messages as they arrive. One-time
  codes are shared like any message; they are the main reason for the app.
- The phone stays the only store: another device asks it for conversations
  when the SMS screen opens and keeps nothing after it closes. New messages
  are kept for 24 hours, like mirrored notifications.
- Every paired device; never the website.
- SMS sharing doesn't change mirroring: the owner can keep the SMS app's
  notifications mirrored as a fallback, or turn that app off in Mirroring ›
  Apps (changed by the owner on 2026-12-04; first decided as skipping it).
- Replies in a conversation and new messages to any number or contact.
  Contact names are read on the phone and never stored elsewhere.
- Text only at first; a picture or other MMS part shows as a placeholder.
- A new message shows on the other devices as an Android notification with an
  inline reply, in a channel per phone.
- The phone gets one switch, **Share SMS with my other phones**, off by
  default; turning it on asks for the SMS and contacts permissions. Every
  device has an **SMS** tab (Inbox · Mirroring · SMS · Devices). Until a
  paired phone shares, it says how to turn sharing on, with a button to this
  phone's own switch when it has SMS (changed on 2026-12-05: a hidden tab
  left nothing to find).
- Android limits: only the default SMS app can mark messages read or delete
  them, RCS chats can't be read, and sent texts appear in the phone's own SMS
  app.

Decisions, second round (owner, 2026-12-04):
- Split into T12a, T12b and T12c below, built in that order.
- A new-text notification that contains a 4–8 digit code gets a **Copy
  <code>** button.
- When Android blocks the SMS permissions as a restricted setting, Selfpush
  shows the three steps and a button to its App info page; the setup notes
  also mention Obtainium, which avoids the block.
- A reply goes from the SIM the conversation last used, a new message from
  the phone's default SMS SIM, and a SIM button in the reply box switches.
- Sent status is Sending, Sent or Failed with a reason; never Delivered,
  since delivery reports can't be trusted (see `spikes/android-sms`).
- The SMS tab lists conversations (name, last message, time, unread in bold)
  and opens one as chat bubbles with a reply box; list and conversation side
  by side on large screens.
- Opening the tab fetches the 50 most recent conversations; a conversation
  opens with its latest 100 messages and **Load older** fetches more.
- While the phone doesn't answer, the tab shows "Asking <phone>…", and after
  about 20 seconds "<phone> didn't answer: it may be offline or asleep" with
  **Try again**; new texts from the last 24 hours still show.
- With several sharing phones, a phone chooser sits at the top of the tab.

Finding (2026-12-04): Android 17 hides a text that contains a one-time code
from apps that read SMS and target API 37, for three hours after it arrives:
the new-text broadcast is withheld and SMS store queries leave it out. The
default SMS app, the assistant and companion-device apps are exempt; apps
targeting API 36 or lower are not affected. Android 17 on the Galaxy S20 FE
also hides codes from notification listeners, so mirroring can't carry them.
Decision (owner): Selfpush targets API 36. If Android extends the rule to all
apps, the fallback is making Selfpush the default SMS app.

### T12a: Relay new texts with reply

- [x] Complete

The **Share SMS with my other phones** switch with its permission setup, new
texts as notifications on the other devices with inline reply and Copy code,
and replies sent from the right SIM with their status.

Progress:
- Built on 2026-12-04 (branch `docs/t12-plan`). Checked the same day with the
  Galaxy S20 FE sharing and the Pixel 9 showing: Selfpush installed over adb
  got the normal permission prompts; a text sent to the Samsung's UK SIM
  appeared on the Pixel within seconds as a conversation notification
  labelled with the phone and SIM ("SM-G780F dev · 3"), with Android's
  suggested replies; an inline reply typed on the Pixel was sent from the
  same SIM (stored as sent on SIM 1), the notification changed to "Sent from
  SM-G780F dev", and the reply arrived on the Pixel as an SMS about two
  seconds later. Copy code and the blocked-permission card were not tried on
  the phones (code detection is covered by JVM tests).
- A text with a code then never reached Selfpush on the Samsung, while
  Pushbullet (the assistant there) saw it: the Android 17 rule above. Fixed
  by targeting API 36 and by watching the SMS store as well as the new-text
  broadcast (a WorkManager content trigger; a text found both ways is shared
  once, and sharing starts after the newest stored text, never with the
  history). Rechecked the same day: the code text reached the Pixel with
  **Copy 12348**.
- Tapping Copy and the blocked-permission card still need a check on the
  phones.

### T12b: Browse SMS conversations

- [x] Complete

The SMS tab: conversations and messages fetched from the phone on demand,
reply box with SIM button, list-detail on large screens, the phone chooser,
and the waiting and offline states.

Progress:
- Built on 2026-12-04 (branch `feat/t12b-sms-tab`), not yet checked on the
  phones. A sharing phone tells each paired device that it shares (again
  when a device is paired later, and when it stops); a shared text or an
  answer also counts. Questions and answers travel as envelopes that live two
  minutes; the asking device keeps answers in memory only. An answer fits in
  one envelope (16 KiB), so a conversation may come with fewer than 100
  messages and **Load older** fetches the rest. MMS show their text part
  marked MMS; a conversation with only MMS isn't listed yet.
- New texts from the last 24 hours show while the phone doesn't answer
  (built 2026-12-05): the receiving device keeps each shared text for a day,
  sealed with its Keystore key, and drops a phone's texts when it stops
  sharing. The list shows them grouped by sender under the asking or
  no-answer state; a conversation opened from them shows its recent texts and
  finds its thread once the phone answers.
- Checked on the phones on 2026-12-05 (v0.6.1, Galaxy S20 FE sharing, Pixel
  9 showing, both Android 17): the list and a conversation load, the
  conversation hides the tab bar, a reply goes from each SIM, and with the
  Samsung in airplane mode the tab says it didn't answer while the last 24
  hours' texts still show, and a conversation opened from them shows its
  texts. A new text reached the Pixel in about 1.3 seconds.
- Not checked: **Load older**, since no conversation was long enough.
- Found on the phones:
  - Android 17 hides texts that Selfpush sends from Selfpush's own reads.
    They are stored as restricted, and only the default SMS, dialer and
    assistant apps can read them. A sent text arrived but never showed in the
    list or the conversation. Fix: the sharing phone keeps a sealed record of
    the texts it sent and adds them to its answers (PR #37). Checked the
    same day: a reply sent from the Pixel showed as the conversation's last
    message and as a sent bubble once the Samsung answered again. Texts
    sent before the fix still don't show.
  - The **Try again** action on the no-answer banner was hard to read in the
    dark theme (fixed in PR #36).
  - Once, the first question to one conversation got no answer; **Try again**
    worked.

### T12c: Send a new text

- [x] Complete

**New message** to any number or contact, with contact search on the phone.

Progress:
- Built on 2026-12-04 (branch `feat/t12c-new-message`), not yet checked on
  the phones. **New message** on the SMS list opens a To field: typing two
  or more characters searches the sharing phone's contacts (name or number,
  up to 20 numbers, answered like other questions and kept in memory only);
  choosing one, or typing a number, enables Send. The text goes from the
  phone's default SMS SIM unless the SIM button picks another, and shows
  Sending, Sent or Not sent. After the first send the recipient is fixed;
  back on the list, it asks the phone again so the new conversation shows.
- Checked on the phones on 2026-12-05: contact search finds names and
  numbers, a text to a typed number went Sending → Sent with the recipient
  fixed, and arrived about 9 seconds later, and texts sent from each SIM
  (3 and MEDIONmobile) both arrived on an iPhone. The new conversation
  didn't show on the list because of the Android 17 rule under T12b (PR #37).

Before implementation: investigate Android permissions, default SMS app and
distribution-policy requirements, supported interactions, and privacy. SMS
content uses the T7 Android-to-Android encryption; it is never shown in the web
interface.
Define which devices can access messages and how access and notification content
are controlled. Split this into smaller tasks once the approach is decided.

Verification: On real devices, enable and disable sharing, receive and read a
message on another device, exercise supported interactions and notifications,
and verify access revocation and permission-denied behavior.

Dependencies: encrypted pairing and security design (T7); platform feasibility.
Scope: Large.

## Checkpoint: Release

- [ ] All selected release tasks pass their acceptance criteria.
- [ ] Remaining optional tasks are explicitly deferred.
- [ ] Real-device delivery limits and the encryption scope are published.
- [ ] A human approves release.
