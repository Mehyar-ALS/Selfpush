# Android client plan

This plan covers the Android app for Selfpush (see "Project name" in `plan.md`). It follows `plan.md`: the server owns durable state, live pushes and events are only hints, and the app is the first client to ship. Task IDs (A1...) map to the backlog in `todo.md`.

Confirmed: personal/family use on one shared server, with separate account ownership. Content is shared only between devices of the same account; no friends, contacts, or channels. The backend is Go with a minimal web interface and Docker Compose deployment. Distribution through GitHub releases or F-Droid first and Google Play later, and no iOS, remain planning assumptions.

## 1. What the app must do

| Capability | Phase | Platform hook |
|---|---|---|
| Enroll this phone with a server, revoke it | 1 | Web-generated single-use key by paste/QR; device credential in Keystore-wrapped storage |
| Inbox of notes, links, files from other devices | 1 | Room as source of truth, synced through `/api/v1/events` |
| Share text, links, files to a device | 1 | `ACTION_SEND` / `ACTION_SEND_MULTIPLE` share target |
| Receive pushes when the app is closed | 1 | UnifiedPush distributor, FCM as optional flavor |
| Large file upload and download | 2 | WorkManager long-running worker (`dataSync` FGS) |
| End-to-end encryption and device pairing | 3 | Keystore keys, Tink or libsodium primitives |
| Mirror phone notifications to desktop | 3 | `NotificationListenerService` |
| Dismiss and reply from desktop | 3 | `StatusBarNotification` keys, `RemoteInput` replay |
| Copy text to clipboard from desktop | 3 | Foreground-only, user-initiated (clipboard limits) |
| SMS | Out of scope | Play SMS policy; revisit only for sideload builds |

## 2. Platform baseline

- `compileSdk` and `targetSdk` 37 for Android 17. Use a stable Android Gradle plugin documented to support API 37, with its compatible Gradle and JDK versions [A14]. Google Play currently requires API 36 or higher for new apps and updates; API 37 is this project's compatibility target, not a stated Play requirement [A1].
- `minSdk` 29 (Android 10). That is the release where background clipboard reads were blocked, so it is a sensible floor for the clipboard model. It does not avoid the low-RAM notification-listener limitation: that applies to low-RAM devices running Android Q (API 29) and below, so it still affects the minimum supported release [plan.md P5]. On API 29, check `ActivityManager.isLowRamDevice()` and show notification mirroring as unavailable there instead of requesting access; sharing features remain available. Raising `minSdk` to 30 would remove the case entirely; revisit if no family device needs Android 10, or if family devices are older.
- Edge-to-edge is mandatory: on API 36 the opt-out attribute is disabled [A2]. Use Compose insets from day one.
- Predictive back is on by default for API 36 apps and `onBackPressed` is not called [A2]. Use `BackHandler` or `NavigationBackHandler` only.
- Large screens: orientation and resizability locks can be ignored at smallest width 600dp or wider; Android 17 removes the target-36 opt-out [A2][A15]. Build adaptive layouts (list-detail for inbox).
- 16 KB page sizes: Play blocks non-compliant updates from February 1, 2027 [A3]. The app has no NDK code of its own; check every native dependency (Tink, any crypto or image library) with the APK Analyzer alignment check in CI.

### Android 17 compatibility

- On Android 17, an app targeting API 37 needs `ACCESS_LOCAL_NETWORK` runtime permission for direct connections to a LAN server. Explain and request it when needed; handle denial and later revocation without losing queued sends. Public internet connections do not need this permission [A16].
- Certificate transparency is enabled by default for API 37 targets. Test the actual HTTPS chain on Android 17; connections using custom trust anchors do not undergo CT verification. Never disable certificate validation to make a private server work [A17].
- Android 17 can enforce per-app memory limits for all apps. Persist drafts and sync state, stream large files, and verify recovery after process termination [A15].
- Avoid reflecting on `MessageQueue` internals, which change for API 37 targets. Check dependencies on Android 17, and test draft and keyboard behavior after rotation or resizing [A15].

## 3. Architecture

Follows the official recommendations [A4]: a data layer with repositories, a UI layer in Compose, UDF with ViewModels exposing `StateFlow`, `collectAsStateWithLifecycle`, single activity, Navigation 3, coroutines and Flow between layers. No ViewModel-to-UI one-shot events; results become state.

The data layer is offline-first [A5]: Room is the only source the UI reads. Network results are written into Room, never handed to the UI directly. Writes go into a local outbox table first and are drained by WorkManager.

```mermaid
flowchart LR
  subgraph UI[UI layer - Compose]
    Inbox[Inbox screen] --> VM1[InboxViewModel]
    Compose[Compose sheet] --> VM2[SendViewModel]
    Share[ShareActivity] --> VM2
    Devices[Devices screen] --> VM3[DevicesViewModel]
  end
  subgraph Data[Data layer]
    PR[PushRepository]
    DR[DeviceRepository]
    SR[SyncEngine]
  end
  subgraph Local
    Room[(Room: pushes, devices, outbox, cursor)]
    DS[(DataStore: settings)]
    KS[(Keystore-wrapped secrets)]
  end
  subgraph Remote
    API[REST client]
    WS[WebSocket client - foreground only]
    UP[UnifiedPush / FCM receiver]
  end
  VM1 --> PR
  VM2 --> PR
  VM3 --> DR
  PR --> Room
  DR --> Room
  SR --> Room
  SR --> API
  WS -->|hint| SR
  UP -->|hint| W[WorkManager SyncWorker]
  W --> SR
  PR -->|enqueue| Outbox[OutboxWorker] --> API
```

### Sync rules

1. Every inbound signal (UnifiedPush message, FCM message, WebSocket `tickle`, app start, pull-to-refresh) means only "call `GET /api/v1/events?after=<cursor>`".
2. `SyncEngine` applies events to Room in one transaction and advances the stored cursor in that same transaction. Applying the same event twice must be a no-op (upsert by server id + revision).
3. Outbound sends get a client-generated idempotency key when the user taps Send, stored in the outbox row. Retries reuse that key. The server's unique constraint does the dedup (see `plan.md`, delivery rules).
4. Outbox rows have states `PENDING -> SENDING -> SENT | FAILED_PERMANENT`. A timeout leaves the row in `SENDING` and is resolved by re-sending with the same key, never by creating a new row.
5. Push handlers do no network I/O themselves. FCM's `onMessageReceived` has only a few seconds, so it enqueues expedited work after high-priority messages [plan.md P-series]. UnifiedPush `PushService.onMessage` does the same.

### Live connection

The WebSocket runs only while the app is visible, scoped to `ProcessLifecycleOwner` started state. No foreground service for a persistent socket: Android 12+ blocks starting one from the background, and Android 15 limits `dataSync` services to 6 hours per 24 hours [A6]. Background delivery is the push provider's job.

## 4. Modules

Modularized as recommended [A7], with Now in Android as the structural reference. Keep it small at first; split only where a boundary buys testability.

```
:app                      single Activity, Nav3 graph, Hilt root, flavors
:build-logic:convention   convention plugins (android-library, compose, hilt, room)
:core:model               pure Kotlin data classes (Push, Device, Attachment, ...)
:core:common              dispatchers, Result types, clock
:core:network             Ktor or Retrofit client, DTOs, kotlinx.serialization, auth interceptor
:core:database            Room entities, DAOs, migrations, outbox
:core:datastore           Proto DataStore for settings and sync cursor metadata
:core:data                repositories, SyncEngine, OutboxWorker, SyncWorker
:core:push                PushProvider interface; :core:push:unifiedpush, :core:push:fcm
:core:security            Keystore wrapper, token storage, E2EE (phase 3)
:core:designsystem        Material 3 theme, components, previews
:core:notifications       channels, posting incoming pushes, reply/dismiss actions
:core:testing             fakes, test dispatchers, Room in-memory helpers
:feature:onboarding       server URL, enrollment key paste / QR, permission education
:feature:inbox            list-detail of pushes, open/download attachments
:feature:send             compose sheet, device picker, share target screen
:feature:devices          device list, rename, revoke
:feature:settings         push provider choice, mirroring filters, diagnostics
:feature:mirroring        NotificationListenerService + app filter UI (phase 3)
```

Dependency rule: `feature:*` depends on `core:data`, `core:model`, `core:designsystem`, never on `core:network` or `core:database` directly. `core:push:*` only calls into `core:data` to enqueue sync.

## 5. Tech stack

| Concern | Choice | Reason |
|---|---|---|
| Language | Kotlin, coroutines, Flow | Official recommendation [A4] |
| UI | Jetpack Compose, Material 3, adaptive layouts | Recommended toolkit; API 36 large-screen rules [A2] |
| Navigation | Navigation 3 (stable 1.2.x) | Named in the single-activity recommendation [A4], [A8] |
| DI | Hilt | Integrates with ViewModel and WorkManager (`HiltWorker`) |
| Local DB | Room with KSP, exported schemas, migration tests | Offline-first source of truth [A5] |
| Settings | Proto DataStore | Typed, transactional, replaces SharedPreferences |
| Background | WorkManager 2.12 (expedited + long-running) | Standard persistent work API [A9] |
| HTTP | OkHttp + Retrofit or Ktor client, kotlinx.serialization | Either works; pick one. Ktor eases a later KMP desktop client |
| WebSocket | OkHttp WebSocket or Ktor WS | Foreground only |
| Push | UnifiedPush connector (default), Firebase Messaging (`play` flavor) | Self-hosted push without Google; FCM where available [A10] |
| Images | Coil 3 | Compose-native, coroutine-based |
| Crypto | Android Keystore for key wrapping; Tink for AEAD | Keys non-exportable, can be hardware-backed [A11]. UnifiedPush connector already pulls Tink [A10] |
| Build | Gradle version catalog, convention plugins, R8 full mode | Reproducible configuration and release shrinking |
| Static checks | Android Lint, detekt, ktlint or spotless, Compose lint rules | CI gates |

Build flavors:
- `foss`: UnifiedPush only, no Google libraries. For F-Droid and sideloading.
- `play`: UnifiedPush plus FCM. If no distributor is installed, use FCM via the server's push gateway.

## 6. Push provider abstraction

```kotlin
interface PushProvider {
    val id: String                       // "unifiedpush", "fcm", "none"
    suspend fun register(): Endpoint     // endpoint URL or FCM token
    suspend fun unregister()
    val endpointChanges: Flow<Endpoint>  // re-register with server on change
}
```

- The device record on the server stores `{provider, endpoint, pubKeys}`. The server sends a small opaque payload ("sync, cursor hint"), never content. Phase 3 encrypts even that.
- UnifiedPush: call `resolveDefaultDistributor`; if it returns `ToSelect`, show a dialog before the OS picker, as the connector docs recommend [A10]. Declare a non-exported service handling `org.unifiedpush.android.connector.PUSH_EVENT`.
- No provider (user declines): fall back to periodic WorkManager sync (15-minute floor) and tell the user plainly that delivery will be delayed.
- Diagnostics screen: last push received, last sync, provider, endpoint age, `ApplicationStartInfo.wasForceStopped()` on API 35+ so the user learns why pushes stopped.

## 7. Notifications

Channels, created at startup:

| Channel | Importance | Content |
|---|---|---|
| `incoming_push` | High | Notes and links from other devices |
| `incoming_file` | Default | File received, with progress |
| `transfer` | Low | Upload and download progress (FGS notification) |
| `mirroring_status` | Min | Listener connected or disconnected |

- `POST_NOTIFICATIONS` is requested in context, after the first successful enrollment, not on first launch [A12].
- Incoming-push notifications carry actions: Open, Copy, Download. Copy uses an activity `PendingIntent` triggered by the user's tap; a background service or receiver must not start the activity.
- Tapping opens the inbox detail through a Nav3 deep link.

## 8. Notification mirroring (phase 3)

- `MirrorListenerService : NotificationListenerService`, declared with `BIND_NOTIFICATION_LISTENER_SERVICE`. Do nothing until `onListenerConnected`. Snapshot `activeNotifications` there and send a full reconciliation.
- Map each `StatusBarNotification` to `{key, packageName, revision, title, text, actions[], postTime, isOngoing}`. Drop ongoing and group-summary notifications, our own package, and packages on the user's deny list. Default policy is allow-list, empty at start.
- Write mirror events to the outbox (coalesced by key, latest revision wins), then expedited upload. Never do network I/O inside the listener callback.
- Remote dismiss: `cancelNotification(key)`. Remote reply: find the action with `RemoteInput`, fill it through `RemoteInput.addResultsToIntent`, send the `PendingIntent`. Report `done`, `failed`, or `unknown` back to the server, per the command expiry rules in `plan.md`.
- Android 15 OTP redaction applies to untrusted listeners. A `CompanionDeviceManager` association exempts the app, but it requires the companion device pairing flow (Bluetooth or Wi-Fi scan) [A13]. Treat it as an optional enhancement for a desktop paired on the same LAN; ship without it and document that OTPs arrive redacted.
- Mirroring is gated on E2EE being enabled for the account (`plan.md` security section).
- Play policy: the listener needs a prominent disclosure screen before sending the user to the system access settings.

## 9. Sharing and files

- `ShareActivity` (transparent, `excludeFromRecents`) handles `text/plain`, `image/*`, `*/*`, single and multiple. Persist a URI grant only when the provider permits it; otherwise copy the content to app-controlled storage before the temporary grant expires. Write the outbox row before finishing. No upload in the activity.
- Use the Photo Picker for "attach photo" inside the app and the Storage Access Framework (`OpenDocument`) for other files. No broad storage permission.
- Uploads over a threshold (for example 5 MB) run as a long-running `CoroutineWorker` with `setForeground` and type `dataSync`. Handle `onTimeout` by saving progress (resumable upload offsets from the server) and rescheduling [A6].
- Downloads go through the server's attachment endpoint into app-specific storage, then `MediaStore` insert into `Downloads` on user action.

## 10. Security

- Enrollment: after signing into the web interface using local login or optional Authelia, generate a single-use enrollment key valid for 10 minutes. Enter the server URL and paste the key or scan its QR representation in the app. Redeem it over HTTPS for a distinct revocable device credential; see `plan.md`. The app has no separate browser-approval or OIDC flow.
- The app never collects local/Authelia passwords or embeds the server's OIDC client secret. Show and validate the server identity before submitting an enrollment key; never put the key in URLs or logs. Request local-network permission first when the server requires it on Android 17 [A16].
- Reject expired, cancelled, or consumed keys explicitly. If a redemption response is lost, tell the user to revoke the orphan device in the web interface and generate a new key. Keep enrollment distinct from later E2EE device-key verification.
- HTTPS uses normal certificate validation. For a private CA, provide an explicit, reviewed trust configuration; test it separately from publicly trusted certificates [A17].
- Token storage: encrypt the token with an AES-GCM key held in Android Keystore, store the ciphertext in DataStore. Avoid building on `EncryptedSharedPreferences`; its status in recent `security-crypto` releases needs checking (see the note under Sources).
- E2EE (phase 3): follow the reviewed T7 draft in `tasks/t7-e2ee.md`; do not implement from this summary. The draft's Tink HPKE candidate and QR key-pairing flow are not final until Android API compatibility and protocol review pass.
- Backups: exclude the database's secret tables and key material with `dataExtractionRules`. A restored phone must re-enroll.
- Logging: no notification content in logs, ever. Diagnostics export is redacted.

## 11. Permissions matrix

| Permission | When requested | Feature |
|---|---|---|
| `INTERNET` | Manifest | All |
| `ACCESS_LOCAL_NETWORK` | Android 17+, in context before direct LAN access | LAN server connection [A16] |
| `POST_NOTIFICATIONS` | After enrollment, in context | Incoming pushes |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` | Manifest | Large transfers |
| `RECEIVE_BOOT_COMPLETED` | Manifest | Re-register push, reschedule work |
| Notification listener access | Settings, after disclosure | Mirroring (phase 3) |
| `CAMERA` | When scanning QR | Enrollment (or use the ML Kit / Play code scanner in `play`) |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Not requested | Rely on push instead |
| SMS permissions | Not requested | Out of scope |

## 12. Testing

| Level | Tools | What it proves |
|---|---|---|
| Unit | JUnit, kotlinx-coroutines-test, Turbine, fakes from `:core:testing` | ViewModel state, SyncEngine idempotency, outbox state machine |
| Database | Room in-memory, `MigrationTestHelper` | DAOs and every schema migration |
| Network | MockWebServer or Ktor MockEngine | DTO parsing, error mapping, retries reuse the idempotency key |
| Worker | `work-testing` (`TestListenableWorkerBuilder`) | Retry and backoff, timeout handling |
| UI | Compose UI tests, Robolectric for fast runs, screenshot tests (Roborazzi or Compose Preview Screenshot Testing) | Screens render each state; edge-to-edge and large-screen layouts |
| End to end | Instrumented test against a server in each web login mode | Web generates a key; app enrolls, sends, receives, and is revoked |

Key test cases written before code:
- Same event applied twice leaves Room unchanged.
- Outbox retry after a timeout sends the same idempotency key.
- Revoked token (401) clears local secrets and routes to onboarding.
- Push hint while offline schedules sync with a network constraint and does not crash.
- On Android 17, a LAN server works after local-network access is granted; denial or revocation is explained and queued sends survive. A public server works without that permission.
- Verify public and configured private-CA HTTPS, incoming file shares after process death, draft restoration after rotation, notification actions, and recovery after memory-related termination.
- Exercise the inbox on an Android 17 phone and a resizable tablet or foldable, including large-screen layouts.
- Generate keys after local and Authelia web login; exercise pasted and QR keys, expiry, cancellation, replay, and revocation. Confirm enrollment cannot manage another user's keys or devices.

No numerical performance/resource targets or required benchmark workstream are
part of the agreed scope. Functional recovery and background-delivery checks remain.

## 13. Build and CI

- GitHub Actions (or Azure Pipelines if that is the team standard): `./gradlew lint detekt test`, `assembleFossRelease assemblePlayRelease`, instrumented smoke tests on API 29, 36, and 37 emulators, 16 KB alignment check, dependency license report.
- Run the API 37 LAN permission and background-delivery matrix on an Android 17 physical phone as well as an emulator. Record the device, OS build, transport, permission state, and results [A18].
- Reproducible release builds for F-Droid: no build timestamps, pinned dependency versions in the catalog.
- Signing keys stay outside the repo (CI secrets).

## 14. Tasks

Each task is a vertical slice that runs end to end against the dev server.

### A1. Project skeleton
- Acceptance: multi-module project with convention plugins, `foss` and `play` flavors, Compose theme, empty Nav3 graph, Hilt, `compileSdk`/`targetSdk` 37, CI green. The display name lives only in one `app_name` string resource, and `applicationId` comes from one Gradle property with a neutral placeholder (see "Project name" in `plan.md`).
- Verify: `./gradlew build` in CI; app launches edge-to-edge on API 29 and API 37 emulators.
- Depends on: none. Maps to: groundwork for T3.

### A2. Push delivery spike
- Acceptance: with the app swiped away, a server-sent hint via UnifiedPush (ntfy distributor), and FCM if accepted, triggers durable fetch and display on a Pixel and one non-Pixel device. Report delivery failures, Doze, and force-stop behavior without a numerical latency gate.
- Verify: scripted server endpoint plus logcat timestamps; include Android 17 and a LAN server with permission granted and denied.
- Depends on: A1. Maps to: T1.

### A3. Enrollment and revoke
- Acceptance: paste or scan a web-generated single-use enrollment key; device appears on the generating account and receives its own credential. Revocation clears local secrets on the next authenticated sync.
- Verify: instrumented test with keys generated in local and Authelia modes; exercise 10-minute expiry, cancellation, concurrent redemption, replay, lost responses, and revocation.
- Depends on: A1, server T3a and T3. Maps to: T3.

### A4. Inbox and sync engine
- Acceptance: pushes created on the web appear in the inbox offline-first; airplane mode shows cached items; duplicate events are idempotent.
- Verify: unit tests on SyncEngine; manual web-to-phone check.
- Depends on: A2, A3. Maps to: T4.

### A5. Share target and outbox
- Acceptance: sharing a link from Chrome to "Laptop" arrives once, even with the network toggled during send.
- Verify: outbox unit tests; manual flaky-network test.
- Depends on: A4. Maps to: T5.

### A6. Files
- Acceptance: a 200 MB video uploads in the background with progress, survives process death, resumes after network loss.
- Verify: worker tests; manual kill test with `adb shell am kill`.
- Depends on: A5, server T6. Maps to: T6.

### A7. Notification listener spike
- Acceptance: listener captures post, update, and remove for 5 sample apps; documents OTP redaction on Android 15 and work-profile exclusion.
- Verify: written spike report including Android 17 and the low-RAM API 29 limitation.
- Depends on: A1. Maps to: T2.

### A8. E2EE pairing
- Acceptance: two devices exchange keys via QR; server database contains only ciphertext for pushes marked encrypted.
- Verify: inspect server DB; crypto unit tests with known vectors.
- Depends on: A4. Maps to: T7.

### A9. Notification mirroring
- Acceptance: allow-listed app notifications appear on the web while the phone is unlocked; removal propagates and state reconciles after reconnect. No numerical latency gate.
- Verify: instrumented test posting notifications from a test app.
- Depends on: A7, A8. Maps to: T8.

### A10. Remote dismiss and reply
- Acceptance: dismiss and reply from web work for a messaging app with `RemoteInput`; expired commands report `expired`; failures report `failed` or `unknown`.
- Verify: test app with a reply action.
- Depends on: A9. Maps to: T9.

### A11. Release hardening
- Acceptance: R8 full mode, 16 KB check passing, privacy disclosure screens, F-Droid metadata.
- Verify: CI artifacts; Android 17 phone, LAN-permission, TLS, and large-screen scenarios pass.
- Depends on: A6, A10.

Checkpoints: after A2 (is background delivery reliable enough?), after A5 (phase 1 usable daily), after A10 (feature parity target).

## 15. Risks

| Risk | Mitigation |
|---|---|
| OEM battery managers kill push delivery | Measure in A2; diagnostics screen; link to per-OEM guidance |
| User has no UnifiedPush distributor and no Play Services | Periodic sync fallback with clear UI |
| OTP redaction surprises users | Document; optional CDM path |
| Android 17 blocks LAN access without consent | Request in context, explain denial, retain the outbox |
| Android 17 TLS or process-lifetime changes interrupt sync | Test the deployed certificate chain and recovery after process death |
| Authelia is unavailable when generating a key | Block new web login in OIDC mode without fallback; existing valid sessions/keys and device credentials follow their own expiry/revocation rules |
| Play rejects listener use | Prominent disclosure; ship `foss` build first |
| Native dependency breaks 16 KB rule | CI alignment check before every release |

## Sources

- [A1] Target API level requirements: https://developer.android.com/google/play/requirements/target-sdk
- [A2] Android 16 behavior changes (apps targeting 36): https://developer.android.com/about/versions/16/behavior-changes-16
- [A3] 16 KB page sizes: https://developer.android.com/guide/practices/page-sizes
- [A4] Architecture recommendations: https://developer.android.com/topic/architecture/recommendations
- [A5] Offline-first data layer: https://developer.android.com/topic/architecture/data-layer/offline-first
- [A6] Foreground service timeouts: https://developer.android.com/develop/background-work/services/fgs/timeout ; service types: https://developer.android.com/develop/background-work/services/fgs/service-types
- [A7] Modularization: https://developer.android.com/topic/modularization ; reference app: https://github.com/android/nowinandroid
- [A8] Navigation 3 releases: https://developer.android.com/jetpack/androidx/releases/navigation3
- [A9] WorkManager: https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started
- [A10] UnifiedPush Android connector: https://unifiedpush.org/kdoc/connector/
- [A11] Android Keystore: https://developer.android.com/privacy-and-security/keystore
- [A12] Notification runtime permission: https://developer.android.com/develop/ui/compose/notifications/notification-permission
- [A13] Companion device pairing: https://developer.android.com/develop/connectivity/bluetooth/companion-device-pairing
- [A14] Android 17 SDK setup: https://developer.android.com/about/versions/17/setup-sdk
- [A15] Android 17 behavior changes: https://developer.android.com/about/versions/17/behavior-changes-all ; targeting API 37: https://developer.android.com/about/versions/17/behavior-changes-17
- [A16] Android local network permission: https://developer.android.com/privacy-and-security/local-network-permission
- [A17] Network security configuration and certificate transparency: https://developer.android.com/privacy-and-security/security-config
- [A18] Android 17 device and emulator setup: https://developer.android.com/about/versions/17/get
- Platform constraints P1-P11 and their sources: `plan.md`.

Not verified from primary sources in this pass: the deprecation status of `EncryptedSharedPreferences` (check the `androidx.security` release notes before relying on it), and current Coil, Hilt, and Room versions (pin them from their release pages when creating A1).
