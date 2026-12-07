This release lets you send notes, links and files from inside the Android app, and tidies the website's Devices and Admin pages.

## Highlights

* The app's inbox has a **Send** button: write a note or paste a link, attach photos or files, and choose where it goes.
* On the website, each device has its own **Revoke** button, without an Actions menu to open first.
* The Admin page shows the server settings in plain words, grouped by topic.
* The website's left bar no longer repeats your devices under the Devices tab.

### Send from the app

Before, the phone could only send by sharing from another app. Now the inbox has a **Send** button that opens **New push**. Choose **To** (all devices, or one), add an optional title, and write a note or paste a link: text that is one web address is sent as a link. **Photos** and **Files** attach any number of files; each file arrives as its own push, with the title and note on the first. Sending works offline like a share: the push waits in the inbox until the server has it. Leaving with something written asks before discarding it.

### Revoke in one click

On the website's Devices tab, each device used to hide its only action behind an **Actions** menu and a **Confirm revoke** button. Now the row has a **Revoke** button that revokes the device straight away. A revoked device must be enrolled again with a new key.

### Readable server settings

The Admin page listed Compose variables such as `APP_UPLOAD_MAX_MB` with raw values. Now the settings are grouped under **Sign-in**, **Files and messages** and **Server**, in words such as "Largest file: 100 MB" and "Files stay downloadable for 30 days". Each still names its variable in small print, so you know what to change in Compose. The page also shows how long encrypted items wait for their device, which it did not show before. The Server card keeps only the build and the privacy note; the health check, update and delivery test lines are gone.

## What's Changed

### ✨ Features

* feat(android): send notes, links and files from inside the app (e5c64d7)
* feat(web): show admin server settings in plain words and trim the Server card (ad95229)
* feat(web): revoke a device with one click instead of an Actions menu (a0326ce)
* feat(web): drop the sidebar's device list; the Devices tab covers it (47faccc)

### 🔧 Other

* chore: release 0.10.0

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.9.0...v0.10.0

## Downloads

`selfpush-v0.10.0.apk` is the Selfpush Android app for Android 10 or newer. It is signed with the project's release key and updates v0.2.0 and later in place, keeping the sign-in, pairing and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it, or let Obtainium update it.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.10.0` (amd64 and arm64). It has no database change, and the app works with a v0.9.0 server, so the server and the phones can be updated in either order.
