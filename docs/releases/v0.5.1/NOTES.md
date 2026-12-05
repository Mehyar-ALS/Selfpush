This release makes the SMS tab easy to find: it is always there, and says how to set up sharing when no phone shares its texts yet.

## Highlights

* The **SMS** tab now shows on every device, with setup steps until a paired phone shares its texts.

### The SMS tab is always there

Before, the **SMS** tab stayed hidden until a paired phone shared its texts, so there was nothing to open and no hint why. Now it is always in the tab bar. Until a paired phone shares, it says how to turn on **Share SMS with my other phones** in Mirroring, and that both phones must be paired in Devices; on a phone with SMS, **Share this phone's texts** opens that switch. As soon as a phone starts sharing, its conversations load.

## What's Changed

### 🐛 Fixes

* T12b: always show the SMS tab, with setup steps until a phone shares in https://github.com/Mehyar-ALS/Selfpush/pull/22

### 🔧 Other

* chore: release 0.5.1 in https://github.com/Mehyar-ALS/Selfpush/pull/23

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.5.0...v0.5.1

## Downloads

`selfpush-v0.5.1.apk` is the Selfpush Android app for Android 10 or newer. It is signed with the project's release key and updates v0.2.0 and later in place, keeping the sign-in, pairing and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it, or add the repository to Obtainium, which also keeps SMS permissions from being blocked.

The server is unchanged from v0.5.0; a server on v0.5.0 works with this app. The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.5.1`.
