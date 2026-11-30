This release gives Selfpush its emerald paper plane icon and refreshes the website's look.

## Highlights

* The Android app has a new emerald paper plane icon, also in the status bar and in themed icons.
* The website uses the same emerald accent, follows the system's light or dark mode and text size, and has larger touch targets.

### New app icon

The blue launcher icon is replaced by an emerald paper plane. With themed icons turned on, the plane keeps its fold instead of showing as a flat shape, and the notification icon in the status bar has the same outline.

### Refreshed website

Every page of the website has been restyled with the emerald accent. Pages follow the system's light or dark mode and its text size setting, buttons and fields are larger and easier to tap, and fields show when an entry is not valid. Hints such as the password rules now appear above the field they describe, and phone keyboards no longer autocorrect usernames or codes.

## What's Changed

These commits went straight to `main`, without pull requests.

### ✨ Features

* feat(android): emerald paper plane app icon in https://github.com/Mehyar-ALS/Selfpush/commit/e22a784
* feat(web): modernize web UI per modern web guidance in https://github.com/Mehyar-ALS/Selfpush/commit/26a3fdf

### 🔧 Other

* chore: release 0.2.1 in https://github.com/Mehyar-ALS/Selfpush/pull/5

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.2.0...v0.2.1

## Downloads

`selfpush.apk` is the Selfpush Android app for Android 10 or newer, including the Pixel 9. It is signed with the project's release key and updates v0.2.0 in place, keeping the sign-in and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.2.1`. Update the deployed server to get the refreshed website. This release changes no data, so the update needs no database migration.
