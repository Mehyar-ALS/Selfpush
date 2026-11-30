This release lets you send files from the website and download them from the inbox.

## Highlights

* Send a file from the website's **Inbox** page, with an optional title and note, to all devices or one device.
* Files in the inbox have a download link and show their size and how long they stay available.
* The server deletes a file's content after a set number of days (30 by default) and keeps the push, marked as expired.

### Send and download files

The inbox's send form has a new **File** field. A push carries a note, a link, or a file with an optional note, but not a link and a file together. Files can be up to 100 MiB by default, and the page warns before sending a file that is too large. In the inbox, each file links to its download and shows its size and the date it expires. Files always download and never open in the browser. Devices can upload and download files through new API endpoints, described in the README.

The Android app does not handle files yet. It shows a file push with its title and note but cannot download the file.

## What's Changed

These commits went straight to `main`, without pull requests.

### ✨ Features

* feat(server): T6 file upload and download in https://github.com/Mehyar-ALS/Selfpush/commit/aeccfb1

### 🔧 Other

* chore: release 0.3.0 in https://github.com/Mehyar-ALS/Selfpush/pull/6

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.2.1...v0.3.0

## Downloads

`selfpush.apk` is the Selfpush Android app for Android 10 or newer, including the Pixel 9. It is signed with the project's release key and updates v0.2.0 and v0.2.1 in place, keeping the sign-in and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it. The app has not changed since v0.2.1 apart from its version number.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.3.0`. Before updating the server:

* **Back up the data volume.** The new server upgrades the database to store files when it starts, and older images refuse to start on the upgraded database. Restoring the backup is the only way back to an older version.
* **Raise the reverse proxy's request body limit** to at least the upload limit, for example nginx `client_max_body_size 100m;`, and allow slow transfers. Otherwise larger uploads fail at the proxy.
* Optionally set `APP_UPLOAD_MAX_MB` (largest file in MiB, default 100) and `APP_UPLOAD_RETENTION_DAYS` (days a file stays downloadable, default 30) in `.env`. Uploaded files are stored in the data volume under `/data/attachments`.
