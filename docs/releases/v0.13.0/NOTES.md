The website and the Android app feel quicker and smoother, and the phone gets a widget and a clipboard tile.

## Highlights
* The Pushes page sends and deletes without reloading
* Smoother motion and haptic feedback in the Android app
* Send the clipboard from Quick Settings
* A home-screen widget with your recent pushes

### Pushes page without reloads
Sending a push or deleting one on the website no longer reloads the page. A
deleted push can be brought back with Undo for a few seconds. Without
JavaScript the page works as before.

### Smoother Android app
The app now uses Material 3 Expressive. A push grows into its detail screen and
shrinks back, tabs fade into each other, and list items slide in and out instead
of jumping. Swipes, pull to refresh and sending give a small vibration. The app
opens with the system splash screen.

### Send clipboard tile
Add **Send clipboard** to Quick Settings. One tap sends whatever you copied to
all your devices.

### Recent pushes widget
Add **Recent pushes** to your home screen. It lists your newest pushes; tap one
to open it, or tap the pencil to write a new push. It updates by itself when a
push arrives.

## What's Changed
### ✨ Features
* feat(web): send and delete without reloading the Pushes page
* feat(android): expressive motion, haptics, splash, clipboard tile and recent pushes widget
### 🔧 Other
* chore: release 0.13.0

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.12.0...v0.13.0

## Downloads
* `selfpush-v0.13.0.apk`: the Android app, signed with the Selfpush release key. Update it over the installed app.
* `selfpush-chrome.zip`: the extension (0.5.0, unchanged) for Chrome, Edge and Brave (Load unpacked).
* `selfpush-firefox.xpi`: the extension (0.5.0, unchanged) for Firefox, signed by Mozilla.
* `selfpush-firefox.zip`: the same extension, unsigned, as sent to Mozilla.
* `SHA256SUMS`: SHA-256 checksums of these files.
* Server image: `ghcr.io/mehyar-als/selfpush:v0.13.0` (also `:latest`), for Linux amd64 and arm64.

The server has no database change. The new web page behavior needs this server;
the app's new features work with any server from 0.12.0.
