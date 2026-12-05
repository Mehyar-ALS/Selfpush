This release fixes the app freezing when a push arrives while it is open.

## Highlights

* Selfpush no longer freezes ("isn't responding") when a note, link or file arrives while the app is open.

### No more freeze when a push arrives

Before, a push that arrived while Selfpush was open could freeze it: Android showed "Selfpush isn't responding", and the inbox didn't show the new item until the app was closed and opened again. This happened on some phones since v0.4.0. Now the app records each push in the background, so it stays responsive and new items appear in the inbox right away.

## What's Changed

### 🐛 Fixes

* fix(android): stop freezing when a push arrives while the app is open in https://github.com/Mehyar-ALS/Selfpush/pull/32

### 📝 Docs

* docs(tasks): tick merged tasks and record the T4 phone test in https://github.com/Mehyar-ALS/Selfpush/pull/33

### 🔧 Other

* chore: release 0.6.1 in https://github.com/Mehyar-ALS/Selfpush/pull/RELEASE_PR

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.6.0...v0.6.1

## Downloads

`selfpush-v0.6.1.apk` is the Selfpush Android app for Android 10 or newer. It is signed with the project's release key and updates v0.2.0 and later in place, keeping the sign-in, pairing and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it, or add the repository to Obtainium, which also keeps SMS permissions from being blocked.

The server is unchanged from v0.6.0; a server on v0.6.0 works with this app. The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.6.1`.
