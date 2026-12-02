# Selfpush

Status: server deployment foundation implemented; product features remain planned.
Date: 2026-11-25.
Android client details: see `android-plan.md` (architecture, modules, push
abstraction, tasks A1-A11 mapped to T1-T9).
Account and enrollment terminology: see `../GLOSSARY.md`.

## Recommendation

Build an Android-first device-sharing service: send a link, note, or file to
your own devices, then add phone notification mirroring. Start with one
self-hosted server, an Android app, and a web inbox. Add a browser extension
after the delivery protocol survives disconnects and retries.

Confirmed scope: personal or family use, approximately 10 users, 30 enrolled
devices, and 10 simultaneously connected clients on one server. Use Go,
SQLite, local attachment storage, and a minimal HTML/CSS/JavaScript web
interface. Deploy with Docker Compose. Android 17 support is required.
Implementation started with the deployment foundation on 2026-11-25.
See `../README.md` for the runnable surface and deployment instructions.
Local login, device enrollment, and sharing remain unimplemented.

Sharing happens only between devices owned by the same application account.
Several people can have accounts on one server, but they cannot send to each
other. Pushbullet's friends, contacts, channels, and channel subscriptions are
permanently out of scope.

## Project name

The project is called Selfpush. It replaced the working name "Open Pushbullet",
which used another company's product name. Check trademark, app-store, and
domain availability before the first public release. Keep later renames a
small edit that leaves existing installs alone:

- Keep the display name in one place per component: one Android string resource,
  one Go constant used by web templates and the CLI, and one value for the
  browser extension. The Compose service and image names come from a single
  `.env` variable. Leave the Compose project name alone after first deploy,
  or pin the volume with an explicit `name:`, because Compose prefixes volume
  names with the project name.
- Don't put the name in identifiers that existing installs depend on: API paths
  (`/api/v1`), cookie and header names, database tables, storage paths, the
  Compose volume name, the device credential format, and the OIDC client ID.
  Use neutral names such as `session`, `data`, and `app` for these.
- Android `applicationId` and the Go module path name the code, not the
  brand. Put `applicationId` in one Gradle property with a placeholder value,
  and fix it before the first published build; changing it afterwards creates
  a separate app.
- Docs refer to "the application" and use the display name only in titles.

Web login has one configured mode at a time: local username/password or
optional Authelia OpenID Connect. Both deployment options are required.
Android and the later browser extension register using enrollment keys
generated after web login, then use individual device credentials.

"Lightweight" means a small deployment and limited stack complexity here.
There are no numerical resource budgets, latency targets, or required
performance benchmark workstream. Language choice does not guarantee
performance. Durable storage and bounded work remain correctness requirements.

The public-product investigation is saved alongside this plan in
`research.md`. This plan describes a new implementation; it does
not propose copying proprietary code or using Pushbullet's hosted service.

## Product scope

| Capability | Initial release | Later |
|---|---|---|
| Share notes and URLs | Android share sheet, web inbox; one own device or all own devices | Browser context menu and toolbar |
| Transfer files | Authenticated upload/download, explicit limits, expiry | Resumable uploads if usage warrants them |
| History and offline delivery | Durable inbox, replay, per-device received/opened state | Search and richer filters |
| Device management | Web-generated enrollment keys, rename, revoke; display capabilities | None planned |
| Administration | Users, identity linking, retention, upload limits; Compose-owned settings read-only | Additional controls as needed |
| Automation | Scoped API token for publishing notes/links to the token owner's devices | CLI and integrations |
| Phone notifications | After encrypted pairing is ready; app allowlist | Remote dismissal and supported reply actions |
| Clipboard | Explicit send/copy action | Desktop clipboard integration if wanted |
| SMS | Excluded | Feasibility and distribution decision first |
| iOS | Excluded | Sharing and own-app notifications; separate feasibility study |
| Friends, contacts, channels | Permanently excluded | Not planned |

Use explicit "received by device" and "opened" indicators. A successful
server response means stored, not delivered or read.

## Constraints that change the design

1. Android background delivery needs a real-device trial. A WebSocket alone
   does not establish reliable delivery to a sleeping phone. Background
   foreground-service starts are restricted, and FCM gives limited processing
   time. Use a transport adapter and test the chosen route under Doze and OEM
   battery policies. [P1][P2]
2. Self-hosted data and vendor-independent push are different requirements.
   UnifiedPush supports self-hosted distributors. FCM remains a pragmatic
   optional Android route, with a Google dependency. Notifications should
   carry only an opaque wake-up hint; fetch authorized data from our server.
   Fetch-and-display behavior must pass the background execution trial. [P2][P3]
3. Ordinary Android apps cannot read the clipboard in the background on
   Android 10+. Start with user-initiated sharing. [P4]
4. Android provides notification-listener access, but work-profile policy
   can prevent access. Android 15 also redacts detected OTP notifications for
   untrusted listeners. Show these limitations rather than promising complete
   mirroring or attempting to bypass protection. [P5][P6]
5. A reply is possible only when the source notification exposes a suitable
   action. The phone must retain the local action handle; never serialize a
   PendingIntent and pretend it can execute on the server. [P7]
6. Google Play restricts SMS permissions. Cross-device SMS synchronization
   is a listed exception subject to review, not automatic approval. Sideloading
   does not remove Android runtime-permission or background restrictions. [P8]
7. Normal iOS app APIs do not offer Android-style access to other apps'
   notifications. Apple's notification service extension handles notifications
   for its containing app. Own-app remote notifications use APNs; ordinary
   iOS support cannot promise a fully vendor-independent push path. [P9][P10]
8. A browser extension's background worker can terminate. Persist its cursor
   and reconnect state. Chrome 116+ supports WebSocket activity extending worker
   lifetime, but recovery remains necessary. An extension cannot receive while
   the browser is closed; a native desktop agent would be a separate feature. [P11]

## Proposed architecture

```mermaid
flowchart LR
    A[Android app] <-->|HTTPS and live events| S[Single application server]
    W[Web inbox] <-->|HTTPS and live events| S
    E[Browser extension - later] <-->|HTTPS and live events| S
    B[Automation script] -->|Scoped publish token| S
    W -. Optional browser sign-in .-> I[Authelia OIDC provider]
    S -. Optional discovery and token exchange .-> I
    S --> D[(SQLite)]
    S --> F[Local file volume]
    S --> Q[Push adapter]
    Q --> U[Self-hosted UnifiedPush distributor]
    Q -. Optional .-> G[FCM]
    U --> A
    G --> A
```

Agreed implementation:

| Part | Choice | Reason |
|---|---|---|
| Server | Go standard HTTP server, one process, embedded web assets | Small deployment and shared API/event logic |
| Persistence | SQLite on a local persistent volume | Suitable starting point for one instance and a few users |
| Files | Local persistent directory behind authorized API | Avoid a mandatory object-storage service |
| Android | Kotlin with native Android integration | Share sheet, notification listener, background work |
| Identity | Local accounts or optional Authelia OIDC | Standalone use or existing identity infrastructure |
| Web | Server-rendered HTML, CSS, small locally served JavaScript modules | Secondary interface without Angular, a SPA, or a separate frontend build pipeline |
| Browser extension | Later independent client of the same API | No dependency on the web UI framework |
| Deployment | Docker Compose application service plus persistent volumes | Connect to an existing TLS reverse proxy and optional Authelia |

No Redis, message broker, Kubernetes, or mandatory cloud storage in the initial
deployment. Authelia is a separate dependency only in OIDC login mode. The
database outbox provides durable work scheduling. This design deliberately
supports a single server instance; horizontal scaling is outside the initial
scope.

Rust and Angular were considered. Go reduces implementation complexity for
this HTTP/database service; plain web assets fit the secondary web interface.
Use maintained libraries where authentication or protocol handling requires
them. Keep the web interface to login, enrollment/device management, a basic
inbox, sending/downloading shared content, and authorized administration.
T7 encrypted payloads are Android-to-Android only; browser views and actions
for sensitive encrypted content remain disabled until a separately reviewed
browser-crypto design is available. The server-served web client cannot protect
itself from a live server that replaces its JavaScript.

A private network/VPN deployment is a useful default for personal use.
Every receiving device must still reach the server to fetch data. A push
provider does not make a private server reachable. Public deployment requires
TLS, hardened authentication, rate limiting, and upload quotas.

## Docker Compose and configuration

The default Compose deployment runs the application with persistent SQLite
and attachment storage. It uses an existing TLS reverse proxy. Document a
separate optional Authelia deployment example; standalone installations must
not require Authelia. A self-hosted push distributor is a separate service
when that transport is selected.

Compose supplies startup settings: listen address, canonical public URL,
storage paths, login mode, Authelia issuer/client/callback configuration, and
secret-file references. Keep secrets out of committed Compose examples and
browser-readable configuration. Validate startup settings and fail explicitly
on invalid configuration; never silently change authentication mode.

The administrator web interface manages local users, identity linking,
account/session/device revocation, retention, and upload limits. Authenticated
users manage their own devices and enrollment keys. Persist editable settings
in SQLite; authorize and validate every change. Compose-owned settings are
read-only in the web interface, with secrets omitted. There is no competing
web override for a startup setting.

Provide an explicit operator-only local-admin bootstrap and recovery command,
usable through the application container. Never expose an unauthenticated
first-visitor setup page. Document persistent volumes and upgrades. There is
no backup or restore: shared data is disposable, and a wiped server requires
devices to re-enroll.

## Web login and account identity

Select exactly one interactive login mode in Compose. Local mode uses
administrator-created username/password accounts, a maintained password-hash
implementation, rate-limited login, and the same protected web sessions as OIDC
mode. There is no public registration or email/reset-email dependency.
Administrators can reset local passwords with an operator-only server command.

In Authelia mode, disable local password login, including for linked users.
An outage must not enable a password bypass. Recovery requires an explicit
operator action. Retain the application's own account ID as the owner of data
and devices regardless of login mode.

### Optional Authelia login

The server is an OIDC relying party; Authelia is the identity provider. Enable
Authelia's OIDC provider and statically register the server as a confidential
client with an exact HTTPS callback, `authorization_code`/`code`, and PKCE
`S256`. Configure the server's canonical issuer URL, client ID, callback, and
client secret. Store the secret outside the repository. Request `openid` and
only additional scopes needed for the selected access policy. Authelia calls
its OIDC provider an open-beta feature, so verify the chosen release during
implementation. [P12][P13][P14]

For web login, use a maintained OIDC library with Authorization Code + PKCE,
transaction-bound `state` and `nonce`, a top-level GET callback, and discovery
for the configured issuer. Validate the ID token signature, allowed algorithm,
exact issuer, audience, expiry, and nonce before issuing an application
session; handle signing-key rotation and fail closed on validation errors. Map
external identities by `(issuer, subject)`, never by email alone. If group claims
are needed, request the appropriate scope and obtain claims from UserInfo, verifying its
subject matches the ID token. Provision only identities or groups explicitly
allowed by the administrator. An allowed identity opens its linked application
account or creates a new application account on first login; the app does not
create users in Authelia. Configure the initial administrator's subject
or verified group rather than making the first arbitrary login an admin.
[P15][P16]

Authelia applies its configured policy, including MFA when required, during
sign-in. The application still authorizes each user, device, and API resource.
Use bounded server-side sessions with Secure, HttpOnly, SameSite=Lax cookies
and CSRF protection; rotate the session after login. The GET callback permits
the Lax transaction cookie to accompany the browser's return. Do not log
authorization codes or load third-party assets on the callback. Do not trust
client-supplied identity headers; configure the reverse proxy to strip spoofed
forwarding headers and use the canonical issuer and callback. The browser and
server must both be able to reach the configured Authelia URL with valid TLS.

### Linking a local account to Authelia

An administrator explicitly links a verified Authelia `(issuer, subject)` to
an existing application account. Verify the identity through a successful OIDC
transaction bound to the linking request; do not accept an unverified email
claim or a user-supplied subject as proof. A linking transaction proves identity
only; it does not create a second account or issue a normal login session.
Enforce a unique external-identity mapping and authorize and audit changes.

Link existing local users before admitting their Authelia identities for normal
login. This preserves the application account ID, inbox, devices, credentials,
and settings. Switching the configured login mode must not silently revoke or
reassign devices; explicit account/device revocation remains available. Local
password login stays disabled in Authelia mode. If an identity already belongs
to another populated application account, reject the link with an actionable
conflict. General-purpose merging of two populated accounts is out of scope.

### Device enrollment

After web login in either mode, an authorized user generates a high-entropy
single-use enrollment key for their account. Display it as text and QR for
10 minutes; allow cancellation. Android and the browser extension accept the
server URL plus this key and redeem it over HTTPS for a distinct, revocable
device credential. Each additional device requires a new enrollment key.
Clients never collect local/Authelia passwords or contain an OIDC client secret.

Store only a verifier of the enrollment key, bind it to its owning account,
and atomically consume it with device creation and credential issuance.
Expired, cancelled, or replayed keys fail explicitly; concurrent redemptions
must produce at most one device. Rate-limit generation and redemption.
Show the key only when generated; redact it from logs, browser history, and
analytics. Never place device credentials in redirect URLs. If a successful
redemption response is lost, generate a fresh key and revoke the orphan device;
do not make a consumed enrollment key reusable.

An enrollment key is a bearer secret granting device registration. Possession
within its lifetime is sufficient to redeem it, so warn users to share it only
with their intended device. It is not a reusable account or automation token.
Device enrollment does not establish the later E2EE key-verification protocol.
The ordinary web interface continues to use its web session.

In OIDC mode, an Authelia outage blocks new interactive logins; it must not
silently enable an alternate login. Existing application sessions remain valid until expiry or local
revocation. Device tokens remain valid until local revocation or a configured
expiry. Authelia logout or user disablement does not automatically revoke them:
document and provide an administrator action to disable the local account,
revoke its sessions and tokens, and close live connections. Keep automation
tokens separate, scoped, and independently revocable.

## Delivery contract

Define an OpenAPI contract and versioned event schemas before implementation.
The following is a resource outline, not a finished API specification:

| Resource | Purpose |
|---|---|
| `POST /api/v1/enrollments` | Authenticated owner generates a single-use text/QR enrollment key |
| `DELETE /api/v1/enrollments/{id}` | Owner cancels an unconsumed enrollment key |
| `POST /api/v1/enrollments/exchange` | Redeem a key in the request body; atomically create the device and issue its credential |
| `GET/DELETE /api/v1/devices/{id}` | Inspect or revoke an owned device |
| `POST/GET /api/v1/pushes` | Publish to one or all of the caller's own devices, or page through owned history |
| `POST /api/v1/uploads` | Reserve an upload with declared size and media type |
| `PUT /api/v1/uploads/{id}/content` | Stream bytes with an enforced size limit |
| `POST /api/v1/uploads/{id}/completion` | Verify upload and make it eligible for attachment |
| `GET /api/v1/attachments/{id}/content` | Download after checking ownership and expiry |
| `GET /api/v1/events?cursor=...` | Replay authorized durable events |
| `GET /api/v1/live` | Live WebSocket hints using browser-safe authentication |
| `POST /api/v1/receipts` | Record per-device receipt/open state |
| `POST /api/v1/device-commands` | Later: expiring, explicitly authorized actions |

Core records: users, local password hashes, external identity links, settings,
devices, sessions, API tokens, enrollments, pushes,
recipients, attachments, delivery receipts, event log, and transactional outbox.
Add encrypted device-key envelopes and command records in their feature slices.
Notification projections are separate from the durable inbox.

Delivery rules:

- Commit an item, its recipients, its event, and its outbox work atomically.
  Return an ID only after that transaction succeeds.
- Use at-least-once transport and deduplicate by stable event/intent IDs.
  Do not advertise exactly-once delivery.
- A client creates one idempotency key per send intent and persists it through
  retries. Claim keys with a unique database constraint scoped to principal and
  operation; reject changed payloads and in-flight duplicates explicitly.
  Retain keys for at least the documented maximum retry/outbox-replay window.
- Use an ordered server cursor, not client timestamps, for catch-up. Define
  replay retention and an explicit cursor-expired response requiring a snapshot.
  Subscribe/replay with a watermark so no event falls between the two.
- Live events and mobile push are hints. On reconnect, query durable state.
  Bound each device's queue and report expiry or quota failures visibly.
- Bound worker and file-transfer concurrency. Stream attachment bytes rather
  than buffering entire files. Disconnect slow live clients when their bounded
  buffers fill; clients recover through durable replay.
- Keep mirroring transient by default. Give updates a source-device ID,
  notification ID, revision, and expiry. Reconcile against a phone snapshot
  after reconnect so missed removal events cannot leave stale notifications.
- Authorize every resource by user/device ownership. A device ID is not a
  credential. Capability flags hide unsupported actions instead of failing
  after the user clicks them.

Use a single structured error format with machine-readable codes. Paginate
history and events. Define validation limits and retry behavior in the contract.
Long-lived credentials must not appear in WebSocket URLs or access logs.

## Privacy and security

Shared notes, links, and files are server-readable: they travel over TLS and
remain available to the server administrator and the web interface. Label
this clearly. They are not end-to-end encrypted, and that will not change.

Only mirrored notifications, notification actions, and shared SMS are
end-to-end encrypted, Android to Android. Before enabling them, implement a
reviewed E2EE design using maintained cryptographic libraries.
Choose the protocol during that milestone; do not invent cryptographic
primitives. Enrollment credentials do not verify crypto identities; use the
separate QR pairing ceremony and key lifecycle in `tasks/t7-e2ee.md`. Keep
private keys in platform-protected storage. A server-served web client cannot
protect against a malicious server that changes its JavaScript; document that
trust boundary. The owner runs the server for themselves, so the E2EE threat
model is a read-only server-data breach, not a hostile operator or server-state
rollback (see T7 in `todo.md`).

Revocation must close active sessions and prevent future delivery and key
distribution. It cannot erase content or keys already downloaded. Keep
routing metadata exposure explicit; E2EE does not hide device IDs, timing,
or ciphertext sizes from the relay.

Notification access is off until the user grants it. Use a local app allowlist,
exclude sensitive apps by default, avoid content logging, and provide pause
and clear-history controls. Do not retain notification content on the server
beyond its delivery TTL by default.

Use bounded browser sessions in secure HttpOnly cookies with CSRF and Origin
protection; native clients use revocable credentials stored securely. Store
verifiers of high-entropy device and automation tokens rather than plaintext
bearer credentials. Automation tokens are publish-only by default. Do not
expose notification reads or remote-control commands to a basic automation
token.

Serve files as downloads with safe filenames, authorization, size limits,
and expiry. Clean up abandoned uploads. Never fetch arbitrary submitted URLs
on the server in the initial release; link previews introduce SSRF risk.

## Implementation sequence

The detailed, unstarted backlog is in `tasks/todo.md`.

| Phase | Tasks | Exit condition |
|---|---|---|
| Foundation | T0 | Go application starts through Compose with persistent storage |
| Feasibility | T1-T2 | Background transport and notification access demonstrated on target phones |
| Sharing MVP | T3a-T3c, T3-T6 | Selected web login, administration, enrollment, sharing, reconnect, and revoke work |
| Private mirroring | T7-T9 | Verified keys, opt-in mirroring, restart recovery, and supported actions |
| Browser and operation | T10-T11 | Browser workflow and hardened deployment work with documented limitations |

SMS, iOS, automatic clipboard sync, and remote file browsing need separate
decisions. They are not dependencies of the sharing MVP. Friends, contacts,
and channels are excluded entirely.

## Acceptance gates

These are proposed targets, not measured results:

- Send 100 online notes with injected retries: 100 unique inbox entries and no
  cross-user delivery. No numerical latency acceptance threshold is imposed.
- Disconnect a device, send 20 items, restart the server, reconnect: all
  unexpired items appear once in the UI. Expired cursors trigger a resync.
- Force Doze, switch Wi-Fi/mobile data, reboot, and kill/restart client
  processes. Record delivery latency and battery use for each selected
  transport. A force-stopped Android app is documented as unable to guarantee
  background receipt until the user reopens it. [P6]
- On Android 17, test a LAN-hosted server with local-network permission
  granted, denied, and revoked; queued sends remain intact. Test a public
  server and the configured HTTPS certificate chain separately.
- In local mode, sign in without Authelia or an email service; test bootstrap,
  password recovery, denied registration, and protected administrator actions.
  In Authelia mode, test its configured MFA policy and reject forged, replayed,
  expired, wrong-issuer, and wrong-audience login responses; local passwords
  must not bypass the selected mode. Test explicit identity linking, duplicate
  identity conflicts, first-login provisioning, and preserved account ownership.
- Enroll Android and the extension using web-generated keys in both login modes;
  test the 10-minute expiry, cancellation, concurrent redemption, replay, and
  wrong-account access. Test app logout/revocation separately from Authelia logout.
- Start the default Compose deployment without Authelia, then exercise the
  optional OIDC configuration. Web settings survive restart, startup settings
  cannot be overridden through the web, and secrets are never returned there.
- File tests cover boundary size, interrupted upload, rejected ownership,
  expired attachment, and orphan cleanup.
- A revoked device cannot use an old token or existing live connection;
  another user cannot enumerate or download its data.
- Notification removal after a disconnection converges to the phone's current
  snapshot. Unsupported replies are disabled. Replayed actions do not cause a
  second invocation; an uncertain result is shown as unknown.
- No notification bodies, SMS content, or credentials appear in application
  logs.

## Risks and decisions to confirm before building

| Decision or risk | Proposed handling |
|---|---|
| Android vs iOS priority | Android first; revise scope if iOS is essential |
| Zero Google/Apple dependency | UnifiedPush trial first; optional FCM only with explicit acceptance |
| Authelia OIDC compatibility | Test a pinned provider release; its OIDC provider is documented as open beta |
| Identity-provider outage or disabled account | Fail new login closed; explicitly revoke already-issued app credentials when access is removed |
| Login mode and migration | Local or Authelia, one mode at a time; explicitly link identities before migration |
| Browser closed, desktop must receive | Requires a native desktop agent; defer unless essential |
| Distribution channel | Private APK for feasibility; choose Play/F-Droid path before SMS work |
| Lost encryption keys | Decide recovery semantics before mirroring ships |
| Several people on one server | Separate accounts; no sharing or notification mirroring between accounts |
| Device battery policies | Test target phone models; publish observed limitations |
| Broad feature parity | Ship sharing first; treat SMS and cross-app actions as separate products |

## Platform and identity sources

All sources accessed 2026-11-25. These platform constraints remain relevant
even where the source describes an earlier Android release.

- [P1: Android foreground-service background-start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)
- [P2: FCM Android message priority and processing window](https://firebase.google.com/docs/cloud-messaging/android-message-priority)
- [P3: UnifiedPush distributors and self-hosted options](https://unifiedpush.org/users/distributors/)
- [P4: Android clipboard access restrictions](https://developer.android.com/about/versions/10/privacy/changes#clipboard-data)
- [P5: NotificationListenerService](https://developer.android.com/reference/android/service/notification/NotificationListenerService)
- [P6: Android 15 changes, stopped state and OTP redaction](https://developer.android.com/about/versions/15/behavior-changes-all)
- [P7: Android direct-reply actions](https://developer.android.com/develop/ui/compose/notifications/create-notification#reply-action)
- [P8: Google Play SMS and call-log permissions](https://support.google.com/googleplay/android-developer/answer/10208820?hl=en)
- [P9: Apple notification service extension](https://developer.apple.com/documentation/usernotifications/unnotificationserviceextension)
- [P10: Apple remote notification server and APNs](https://developer.apple.com/documentation/usernotifications/setting-up-a-remote-notification-server)
- [P11: Chrome extension service-worker lifecycle](https://developer.chrome.com/docs/extensions/develop/concepts/service-workers/lifecycle)
- [P12: Authelia OpenID Connect integration](https://www.authelia.com/integration/openid-connect/introduction/)
- [P13: Authelia OIDC client configuration](https://www.authelia.com/configuration/identity-providers/openid-connect/clients/)
- [P14: Authelia OIDC provider configuration](https://www.authelia.com/configuration/identity-providers/openid-connect/provider/)
- [P15: Authelia OIDC claims and UserInfo](https://www.authelia.com/integration/openid-connect/openid-connect-1.0-claims/)
- [P16: OAuth 2.0 security best current practice](https://www.rfc-editor.org/rfc/rfc9700.html)
- [P17: OAuth 2.0 for native apps](https://www.rfc-editor.org/rfc/rfc8252.html)
