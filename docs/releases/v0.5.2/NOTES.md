This release makes a device's color the same on all your devices.

## Highlights

* Give a device a color once, and every device signed in to your account shows it in that color.

### Device colors follow your account

Before, each phone kept its own colors for your other devices, so giving the Samsung red on one phone left it green on the others. Now the server keeps one color per device: choose it in **Devices** on any phone, and your other devices show the same color in Devices and in the share sheet after their next sync. A color chosen while offline is sent once the phone is back online, and colors you had already picked are shared the first time where the device has none yet.

## What's Changed

### ✨ Features

* feat: share each device's color across the account's devices in https://github.com/Mehyar-ALS/Selfpush/pull/24

### 🔧 Other

* chore: release 0.5.2 in https://github.com/Mehyar-ALS/Selfpush/pull/25

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.5.1...v0.5.2

## Downloads

`selfpush-v0.5.2.apk` is the Selfpush Android app for Android 10 or newer. It is signed with the project's release key and updates v0.2.0 and later in place, keeping the sign-in, pairing and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it, or add the repository to Obtainium, which also keeps SMS permissions from being blocked.

Shared colors need a server running v0.5.2: it adds a `color` column to the devices table on start, after which older server images refuse the database. With an older server the app keeps colors on the phone and sends them once the server is updated.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.5.2`.
