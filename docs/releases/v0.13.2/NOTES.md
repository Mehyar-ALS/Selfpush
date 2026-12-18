The website switches pages faster and has its own icon, and the browser extension remembers where you send.

## Highlights
* Faster page changes on the website
* A Selfpush icon in browser tabs and bookmarks
* The extension's To menu opens on your last device

### Faster page changes
Before, the website downloaded its styles and scripts again on every page.
Now the browser keeps them after the first visit, so moving between Pushes,
Devices and Automation loads only the page itself. An update to the server
still reaches the browser straight away.

### Site icon
Browser tabs, bookmarks and iPhone home-screen shortcuts now show the emerald
paper plane instead of a blank icon.

### The extension remembers where you send
The To menu used to wait for the server before it picked the device you sent
to last, so a quick Ctrl+Enter could send to all devices. It now opens with
that device already chosen.

## What's Changed
### 🐛 Fixes
* fix(web): cache CSS, scripts and icons, and add a site icon
* fix(extension): open the To menu with the last device already chosen
### 🔧 Other
* chore: release 0.13.2

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.13.1...v0.13.2

## Downloads
* `selfpush-v0.13.2.apk`: the Android app, signed with the Selfpush release key. It has not changed since 0.13.1.
* `selfpush-chrome.zip`: the extension (0.5.2) for Chrome, Edge and Brave (Load unpacked).
* `selfpush-firefox.xpi`: the extension (0.5.2) for Firefox, signed by Mozilla.
* `selfpush-firefox.zip`: the same extension, unsigned, as sent to Mozilla.
* `SHA256SUMS`: SHA-256 checksums of these files.
* Server image: `ghcr.io/mehyar-als/selfpush:v0.13.2` (also `:latest`), for Linux amd64 and arm64.

The server has no database change. The website changes need this server; the
extension works with any server from 0.12.0.
