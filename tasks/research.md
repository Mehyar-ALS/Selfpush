# Pushbullet research

Research date: 2026-11-25.
Purpose: understand the product and identify the work needed for a self-hosted alternative.

## What the app does

Pushbullet connects a person's devices through an account-based service.
Its documented workflows include sharing notes, links, and files; seeing Android
notifications on a computer; replying through supported messaging notifications;
and sending SMS through an Android phone. The Android store listing describes
these workflows. Availability and permissions vary by client and OS. [R1][R2]

| Workflow | User experience | Requirement for an alternative |
|---|---|---|
| Share a note or URL | Send content to another device or retrieve it later | Device targeting, durable inbox, offline catch-up |
| Send a file | Upload a file and deliver its metadata/link | File storage, authorized downloads, quotas and cleanup |
| Mirror notifications | See phone notifications on a computer | Android notification listener and a desktop/browser receiver |
| Dismiss or reply | Act on a phone notification remotely | Action routing to the source phone; source app must expose support |
| SMS on a computer | Phone sends/receives carrier messages | Android telephony permissions and a reliable command path |
| Universal Copy & Paste | Synchronize clipboard content | Native OS integration; modern Android limits background clipboard access |
| Automation/channels | Publish via an API or subscribe to updates | Authenticated publishing; optional subscription model |

Sources: sharing and targeting [R1], phone features [R2][R6][R7], clipboard
and transient messages [R5], modern Android clipboard limits [P4 in plan.md].

SMS and replies to messaging notifications are separate features. A notification
reply does not provide complete access to an app's conversation history.
Pushbullet's own Text API describes sending through a selected Android device;
it is not a carrier-independent messaging service. [R2][R7]

## How its documented API works

The service has two distinct data paths:

1. Durable resources: note/link/file pushes, devices, and associated history
   are accessed through an HTTPS/JSON REST API. Authentication uses an access
   token, with OAuth documented for third-party access. Collections support
   pagination and change synchronization, including modified/deleted state.
   [R1][R3]
2. Live events: clients connect to a WebSocket stream. A `tickle` tells clients
   to fetch changed durable resources. An `ephemeral` carries transient JSON
   directly to connected clients; documented uses include notification
   mirroring, dismissals, and clipboard updates. [R4][R5]

That distinction is useful for a replacement: retain shared content for
offline devices, but treat mirrored notification state and short-lived actions
separately. A live connection should never be the only copy of a shared item.
This is a design recommendation based on the documented behavior.

File transfer has an upload step followed by creation of a file push containing
the file URL and metadata. The docs describe targeting a device, the user's
devices, another user, or a channel; those social/channel features would expand
the initial implementation substantially. [R1]

The Text API documents a queue and cancellation if the source Android device
does not come online and synchronize within one hour. This illustrates why
remote actions need explicit expiry and truthful delivery status. It is
documented Pushbullet behavior, not a proposed timeout for our implementation. [R7]

## Encryption

Pushbullet documents client-side encryption for notification mirroring,
Universal Copy & Paste, and SMS, primarily through encrypted ephemerals.
The published scheme describes password-derived symmetric encryption. [R8]

Do not infer that every Pushbullet object is end-to-end encrypted. Those docs
do not establish equivalent protection for ordinary stored push history,
uploaded files, or every SMS API route. The durable resources and file upload
APIs are described separately. [R1][R7][R8]

For the alternative, decide the encryption boundary explicitly. TLS with a
self-hosted server still lets the server administrator read plaintext. E2EE
also requires device identity verification, key recovery, and revocation
semantics; changing the server URL alone does not provide those properties.
These are architectural implications rather than claims about Pushbullet.

## Existing projects worth evaluating first

| Project | Verified focus | Fit for this project |
|---|---|---|
| [ntfy](https://ntfy.sh/) | Self-hostable HTTP publish/subscribe notifications with clients, actions, and attachments [R10] | Start here if the main need is scripts/server alerts. It can also supply a UnifiedPush delivery component; it does not by itself establish Pushbullet-style Android mirroring or SMS parity. |
| [Gotify](https://gotify.net/) | Self-hosted REST sending, WebSocket receiving, web UI, Android client, and separate application/client credentials [R11] | Useful reference for a small notification server and scoped publishers. Phone integration would remain additional work. |
| [KDE Connect](https://kdeconnect.kde.org/) | Paired-device integration including file/URL sharing, notification sync, clipboard, and SMS-related features [R12] | Evaluate before building if phone/computer integration is the priority. Its paired-device model differs from a central, offline-capable push inbox. |

These are scope comparisons, not claims that unlisted features are impossible.
No project was installed or functionally tested during this research.

Licensing matters if reusing implementation code. The checked ntfy root
`LICENSE` contains Apache 2.0; Gotify's server README identifies MIT; the
KDE Connect desktop README identifies GPL licensing. Check the exact component,
file headers, dependencies, and release before incorporation. A server's
license does not establish the license of every mobile client. [R10][R11][R12]

Recommendation: use an existing project if notifications or paired local
devices cover the need. A new service is justified when the desired combination
includes a central device inbox, offline delivery, controlled retention, and
Android integrations under one deployment.

## Evidence limits

The public API reference remains readable, but its changelog ends in June 2020
and includes old examples. Treat it as a description of published contracts,
not proof that every endpoint remains operational today. No authenticated
Pushbullet API calls were made. [R9]

The Android Google Play listing was readable during research and reported an
August 27, 2025 update. Store text establishes advertised functionality, not
successful behavior on every current Android version. [R2]

The official apps and Pro pages returned a JavaScript-dependent fallback in
the page-fetch tool. A current complete client-support matrix, current prices,
and current free/Pro entitlements were therefore not verified. Historical
limits and example response sizes are deliberately excluded as current facts.
In particular, an old API example's maximum upload size is not a present-day
product commitment. [R3][R13][R14]

Local session artifacts mention an APK and extracted resources. They were not
needed for this public-source investigation and were not examined. This report
does not claim APK-derived findings or source-code compatibility.

## Sources

- R1: [Create pushes and file uploads](https://docs.pushbullet.com/#create-push), [upload contract](https://docs.pushbullet.com/#upload)
- R2: [Official Android Google Play listing](https://play.google.com/store/apps/details?id=com.pushbullet.android)
- R3: [API overview](https://docs.pushbullet.com/#api-overview), [syncing changes](https://docs.pushbullet.com/#syncing-changes)
- R4: [Realtime event stream](https://docs.pushbullet.com/#realtime-event-stream)
- R5: [Ephemerals](https://docs.pushbullet.com/#ephemerals), [Universal Copy & Paste](https://docs.pushbullet.com/#universal-copypaste)
- R6: [Mirrored notifications](https://docs.pushbullet.com/#mirrored-notifications)
- R7: [Text API](https://docs.pushbullet.com/#text)
- R8: [End-to-end encryption](https://docs.pushbullet.com/#end-to-end-encryption)
- R9: [API changelog](https://docs.pushbullet.com/#changelog)
- R10: [ntfy project](https://github.com/binwiederhier/ntfy), [self-hosting](https://docs.ntfy.sh/install/), [publishing](https://docs.ntfy.sh/publish/), [root license](https://github.com/binwiederhier/ntfy/blob/main/LICENSE)
- R11: [Gotify server](https://github.com/gotify/server), [documentation](https://gotify.net/docs/)
- R12: [KDE Connect desktop README](https://github.com/KDE/kdeconnect-kde/blob/master/README.md)
- R13: [Official apps page](https://www.pushbullet.com/apps)
- R14: [Official Pro page](https://www.pushbullet.com/pro)

Platform constraints and their primary sources are recorded separately in
`plan.md`, references P1-P11.
