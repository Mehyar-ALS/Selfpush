This release replaces the delivery spike with the real Selfpush Android app. Notes and links sent from the website arrive on the phone with a notification, and you can share text or links from any Android app to your other devices.

## Highlights

* Sign the phone in by scanning the QR code on the website's **Devices** page, or by typing the server address and enrollment key.
* An inbox lists everything sent to the phone, newest first, and keeps it in sync with the server. Unread items are marked.
* Each new push shows a notification. Links open in the browser and notes can be copied.
* Share text or a link from another app to **Send with Selfpush**, then pick all devices or one device. Items you send while offline wait in an outbox and go out when the connection returns. Failed items can be retried or discarded.
* If the device is revoked on the website, the app signs out and asks to be enrolled again.

## What's Changed

These commits went straight to `main`, without pull requests.

### ✨ Features

* feat(android): add production app skeleton and CI workflow in https://github.com/Mehyar-ALS/Selfpush/commit/6aaaade
* feat(android): enroll, register for push, and handle revocation in https://github.com/Mehyar-ALS/Selfpush/commit/015af2e
* Add the Android inbox and sync engine (T5d) in https://github.com/Mehyar-ALS/Selfpush/commit/3c88dc2
* android: T5e share target and outbox in https://github.com/Mehyar-ALS/Selfpush/commit/3a8984b

### 📝 Documentation

* docs(tasks): mark T5b and T5c complete in https://github.com/Mehyar-ALS/Selfpush/commit/f6a25d3

### 🔧 Other

* chore: release 0.2.0, which also makes the Release workflow build the app in `android/` instead of the spike

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.1.1...v0.2.0

## Downloads

`selfpush.apk` is the Selfpush Android app for Android 10 or newer, including the Pixel 9. It is signed with the project's release key, and later releases update it in place. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it.

If v0.1.1 is installed, this release updates it in place. It does not keep the old sign-in, so enroll the phone again, then revoke the old device on the website's **Devices** page.

The app needs an HTTPS server address. Debug builds from CI are a separate app called "Selfpush Dev" (`mby.selfpush.dev`) that installs next to this one.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.2.0`. The server code has not changed since v0.1.1, so the deployed server does not need updating.
