This release brings files to the Android app: share a file from any app to your other devices, and download files sent to the phone.

## Highlights

* Share a file from any Android app to **Send with Selfpush**, then pick all devices or one device.
* Files sent to the phone show their name and size, and **Download** saves them to the phone's Downloads folder.

### Send files from the phone

Before, the share sheet only took text and links. Now you can share one file from any app. Selfpush makes its own copy of the file and sends it through the outbox, so a file shared while offline goes out when the connection returns, like a note. If the upload is interrupted, it starts again from the beginning. Failed files can be retried or discarded, and the outbox shows the server's reason, for example when the file is over the server's size limit.

### Receive files on the phone

Before, a file push showed only its title and note. Now it shows the file's name and size with a **Download** button. The download is saved to Downloads, checked against the file's size and checksum, and can then be opened. A file the server has already deleted says it has expired.

### Known limits

* Only one file can be shared at a time.
* The phone does not know the server's size limit, so a file that is too large is copied first and then refused by the server.
* A download stops if you leave its screen, so stay on the screen until it finishes.

## What's Changed

These commits went straight to `main`, without pull requests.

### ✨ Features

* feat(android): T6 file sharing in https://github.com/Mehyar-ALS/Selfpush/commit/8de294e

### 📝 Documentation

* docs(tasks): track the unreadable Authelia sign-in button in https://github.com/Mehyar-ALS/Selfpush/commit/5c38123

### 🔧 Other

* chore: release 0.4.0 in https://github.com/Mehyar-ALS/Selfpush/pull/7

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.3.0...v0.4.0

## Downloads

`selfpush.apk` is the Selfpush Android app for Android 10 or newer, including the Pixel 9. It is signed with the project's release key and updates v0.2.0 and later in place, keeping the sign-in and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it.

Sending and receiving files needs a server running v0.3.0 or newer. With an older server, the app works as before but cannot send files.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.4.0`. The server code has not changed since v0.3.0. If the server is older than v0.3.0, follow the v0.3.0 notes when updating it.
