This release connects your phones to each other: pair them once, then mirror notifications, act on them, and read and send SMS from another phone, all end-to-end encrypted.

## Highlights

* Pair your devices with one QR scan; a paired device can vouch for the next one.
* Mirror chosen apps' notifications to your other phones, and reply to or dismiss them from there.
* Share your SMS: new texts, with a **Copy** button for one-time codes, and an **SMS** tab to read conversations and send texts from another phone.
* Share to a single device straight from Android's share sheet, with a colour per device.

### Encrypted pairing

Before, everything went through the server as plain pushes. Now each device has its own encryption keys. Pairing two phones takes one QR scan and a check that both screens show the same six words; after that, a paired device can vouch for a new one, so it doesn't need scanning again. What paired devices send each other (notifications, texts, replies) is sealed on the sending phone and opened only on the receiving one; the server relays it without being able to read it, and deletes it after it expires.

### Notification mirroring

The new **Mirroring** tab chooses which apps' notifications go to your paired phones. They show up there under the sending phone's name and disappear when they are dismissed on it. With **Let my other phones reply and dismiss** on, a mirrored notification keeps its reply and button actions, so you can answer a chat from the other phone. Buttons that would open a screen on the sending phone aren't offered, because Android doesn't allow that from the background.

### SMS sharing

Turn on **Share SMS with my other phones** in Mirroring › Texts. New texts then appear on your other phones as conversation notifications with an inline reply, sent back from the same SIM, and a **Copy** button when the text holds a one-time code. The other phones also get an **SMS** tab: it asks the sharing phone for its recent conversations, opens one with its latest messages and **Load older**, and has a reply box with a SIM choice and a **New message** button that searches the phone's contacts. Nothing is kept on the other phones; the sharing phone remains the only place your texts are stored.

### Known limits

* Selfpush targets Android 16 (API 36) on purpose: Android 17 hides texts with one-time codes from apps that target it.
* Sideloaded apps get the SMS permissions blocked as a "restricted setting". Selfpush shows how to allow them in App info; installing through Obtainium avoids the block.
* Pictures and other MMS show only their text; RCS chats can't be read.
* If the sharing phone is offline or asleep, the SMS tab says it didn't answer. New texts still arrive as notifications.

## What's Changed

### ✨ Features

* feat: add device encryption keys, one-scan pairing and vouching in https://github.com/Mehyar-ALS/Selfpush/pull/8
* feat: relay end-to-end encrypted envelopes between paired devices in https://github.com/Mehyar-ALS/Selfpush/pull/9
* T8: mirror selected notifications between paired phones in https://github.com/Mehyar-ALS/Selfpush/pull/12
* T9: dismiss and use buttons of mirrored notifications from another phone in https://github.com/Mehyar-ALS/Selfpush/pull/16
* T12a: share new texts with paired devices, with reply and Copy code in https://github.com/Mehyar-ALS/Selfpush/pull/18
* T12b: browse a sharing phone's SMS conversations and reply from the SMS tab in https://github.com/Mehyar-ALS/Selfpush/pull/19
* T12c: write a new text to any number or contact from the SMS tab in https://github.com/Mehyar-ALS/Selfpush/pull/20
* feat(android): add direct share device targets in https://github.com/Mehyar-ALS/Selfpush/commit/889fb7e
* feat(android): add device colors for direct share in https://github.com/Mehyar-ALS/Selfpush/commit/c70654d
* feat(server): add device crypto identity directory in https://github.com/Mehyar-ALS/Selfpush/commit/d5467f6
* feat(android): show app version and version release APK in https://github.com/Mehyar-ALS/Selfpush/commit/6bcc9ed
* feat(android): refresh Compose screens with emerald styling in https://github.com/Mehyar-ALS/Selfpush/commit/af5a437

### 🐛 Fixes

* fix(web): restore readable sign-in buttons in https://github.com/Mehyar-ALS/Selfpush/commit/7555f71

### 📝 Docs

* docs(tasks): add direct share targets (T6b) and record the T6 phone test in https://github.com/Mehyar-ALS/Selfpush/commit/bc510d9
* docs: record the SMS mirroring and swipe checks in https://github.com/Mehyar-ALS/Selfpush/pull/13
* docs: record the T2 reboot check and mark T2 complete in https://github.com/Mehyar-ALS/Selfpush/pull/15

### 🔧 Other

* T2: notification-access test app and T8 decisions in https://github.com/Mehyar-ALS/Selfpush/pull/11
* ci: sign dev builds with the shared debug key by path in https://github.com/Mehyar-ALS/Selfpush/pull/10
* spike: reply through activity actions and record the SMS reply in https://github.com/Mehyar-ALS/Selfpush/pull/14
* spike: check SMS permissions, history, receiving and sending (T12) in https://github.com/Mehyar-ALS/Selfpush/pull/17
* chore: release 0.5.0 in https://github.com/Mehyar-ALS/Selfpush/pull/21

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.4.0...v0.5.0

## Downloads

`selfpush-v0.5.0.apk` is the Selfpush Android app for Android 10 or newer. It is signed with the project's release key and updates v0.2.0 and later in place, keeping the sign-in and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it, or add the repository to Obtainium, which also keeps SMS permissions from being blocked.

Pairing, mirroring and SMS need every device on v0.5.0 and a server running v0.5.0: the server adds tables for device keys, vouches, pairing messages and encrypted envelopes, created on start. `APP_ENVELOPE_RETENTION_DAYS` (default 7) sets how long the server keeps an undelivered envelope.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.5.0`.
