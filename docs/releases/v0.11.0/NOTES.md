Selfpush now works in your desktop browser: an extension for Firefox, Chrome, Edge and Brave.

## Highlights

* Send the page you are on, a link, or selected text to your devices.
* Get pushes in the browser as notifications. Links open in a new tab.
* Change your own password on the new **Account** page. Passwords now need 8 characters.

### Browser extension

Connect the browser with a key from **Devices** → **Add a device**. Then click the toolbar button to send the page, with an optional note, to all devices or one. Right-click a link or selected text to send it to all devices.

Pushes sent to the browser show as notifications. A link also opens in a background tab; you can turn this off in the extension's settings. A push arrives within a second, or within half a minute if the browser has put the extension to sleep.

### Account page

Click your name at the top of the website to open **Account**. There you can change your password. The change signs out your other sessions.

## What's Changed

### ✨ Features

* feat(extension): Firefox add-on that sends pages, links and selections (5df0e3c)
* feat(extension): receive pushes in Firefox: notifications and links opened in a tab (391fa94)
* feat(extension): run in Chrome and other Chromium browsers too (1ff81c7)
* feat(web): change your own password on a new Account page (6792830)
* feat: allow passwords from 8 characters (6c89d0d)

### 🐛 Fixes

* fix(extension): require Firefox 140 (Android 142) for data collection consent (cb9b9e6)

### 🔧 Other

* chore: release 0.11.0

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.10.0...v0.11.0

## Downloads

* `selfpush-v0.11.0.apk`: the Android app (Android 10 or newer). It updates the installed app in place.
* `selfpush-firefox.xpi`: the Firefox add-on, signed by Mozilla.
* `selfpush-chrome.zip`: the extension for Chrome, Edge and Brave.
* `SHA256SUMS`: checksums for the files.

The README explains how to install each one.

Server image: `ghcr.io/mehyar-als/selfpush:v0.11.0` (amd64 and arm64). No database change.
