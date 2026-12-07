This release brings Selfpush to the desktop browser: an extension for Firefox and for Chrome, Edge and Brave that sends to your devices and receives from them.

## Highlights

* **Browser extension**: send the current page, a link or selected text to all your devices or one, from the toolbar button or the right-click menu.
* **Receive in the browser**: pushes sent to the browser show as notifications, and links open in a new tab.
* **One extension for Firefox and Chrome**: the same code runs in Firefox 140+ and in Chrome 121+, Edge and Brave.
* **Change your own password** on the new **Account** page, and passwords now need only 8 characters.

### Send from the browser

Before, only the phone app and the website could send. Now the browser joins your account as a device, with a key from **Devices** → **Add a device**. The toolbar button sends the page you are on, with an optional note, to all devices or one. Right-click a page, a link or selected text to send it to all devices; selected text arrives as a note ending with the page's address. The browser asks once for access to your server, the only site the extension reaches.

### Receive in the browser

Pushes sent to the browser, or to all devices, show as notifications that name the sender. A link also opens in a background tab (turn this off in the extension's settings); clicking the notification goes to that tab, or to the inbox for notes and files. The sender sees the push as delivered. A push arrives within a second while the browser keeps the extension awake, and within half a minute otherwise; pushes sent while the browser was closed show when it starts.

### Account page

Clicking your name at the top of the website opens **Account**. With password sign-in, you can change your password there; the change signs out your other sessions. The minimum password length is now 8 characters.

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

* `selfpush-v0.11.0.apk`: the Android app for Android 10 or newer, signed with the project's release key. It updates v0.2.0 and later in place. The app is unchanged since v0.10.0 apart from its version.
* `selfpush-firefox.xpi`: the Firefox add-on, signed by Mozilla. Open it in Firefox, or use **Install Add-on From File…** in `about:addons`.
* `selfpush-chrome.zip`: the extension for Chrome, Edge and Brave. Unzip it into a folder you keep, then use **Load unpacked** in `chrome://extensions` with **Developer mode** on.
* `SHA256SUMS` holds the checksums.

The README's **Download** section has step-by-step guides for each.

The server image is `ghcr.io/mehyar-als/selfpush:v0.11.0` (amd64 and arm64). It has no database change. The extension needs this server or the v0.10.0 server deployed on 2026-12-07 with the extension change, because older servers refuse requests from the extension's origin.
