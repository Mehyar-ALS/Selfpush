This release renames the Android app to Selfpush and gives it its permanent package name, `mby.selfpush`.

## What's Changed

### ✨ Features

* feat(android): name the app Selfpush with package mby.selfpush in https://github.com/Mehyar-ALS/Selfpush/pull/3

### 🔧 Other

* chore: release 0.1.1 in https://github.com/Mehyar-ALS/Selfpush/pull/4

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.1.0...v0.1.1

## Downloads

`selfpush.apk` is the Selfpush Android app for Android 10 or newer, including the Pixel 9. It is signed with the project's release key, and later releases update it in place. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it.

The app now has a new package name, so Android treats it as a different app from v0.1.0's "Selfpush Delivery Spike". Uninstall the old app, install this one, and enroll the phone again. Revoke the old device on the website's **Devices** page.

Debug builds from CI are now a separate app called "Selfpush Debug" (`mby.selfpush.debug`), so they install next to this one.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.1.1`. The server code has not changed since v0.1.0, so the deployed server does not need updating.
