This release lets you delete pushes: from one phone, or from every device and the server.

## Highlights

* On the phone, swipe a push right to remove it from this phone, or left to delete it from all devices. Both can be undone.
* The phone's inbox menu clears everything from this phone or from all devices.
* The website has a Delete button on each push and a Clear history action.
* The inbox no longer says push delivery is not set up when the built-in connection delivers.

### Delete pushes

Before, pushes stayed until the database was wiped. Now, in the app, swipe a push **right** to remove it from this phone only: your other devices and the website keep it. Swipe it **left** to delete it from all your devices and the server; you have about 12 seconds to tap **Undo**, and the delete still goes out if the app closes or the phone is offline. The **⋮** menu in the inbox clears every push from this phone, or from all devices, after asking. On the website, each push has a delete button, and **Clear history** deletes every push on the page. A deleted push loses its text and file at once, and every device drops it.

### No false "not set up" message

Since v0.7.0 the app delivers over its own connection when no distributor app such as ntfy is installed, but the inbox still said that push delivery was not set up. That message is gone; real delivery problems still show on the Devices tab.

## What's Changed

### ✨ Features

* feat: delete pushes from every device and the server (c667f1b)
* feat(android): swipe right to remove a push here, left to delete it everywhere (a479740)

### 🐛 Fixes

* fix(android): drop the inbox's "push delivery is not set up" banner (5bbfdac)

### 🔧 Other

* chore: release 0.9.0

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.8.0...v0.9.0

## Downloads

`selfpush-v0.9.0.apk` is the Selfpush Android app for Android 10 or newer. It is signed with the project's release key and updates v0.2.0 and later in place, keeping the sign-in, pairing and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it, or let Obtainium update it.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.9.0` (amd64 and arm64). Update the server and every phone together: older servers don't know the delete requests, and an older app would show a push deleted elsewhere as an empty note. The server's and the app's database updates can't be undone by running an older version.
