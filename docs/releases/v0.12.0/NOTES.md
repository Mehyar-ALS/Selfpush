Push titles can now be turned off, and the browser extension shows its version.

## Highlights
* Turn push titles off with one server setting
* The browser extension shows its version

### Turn push titles off
Set `APP_PUSH_TITLES=false` in the server's `.env` (and add
`APP_PUSH_TITLES: ${APP_PUSH_TITLES:-true}` to the app's `environment` if your
compose file is an older copy). The website, the Android app and the browser
extension stop asking for a title, and pushes are shown without one. Titles you
already sent are kept, not deleted: set it back to `true` and they return.

### Extension version
The extension's settings page now shows its version, so you can tell which one
is installed. The Android app shows its version on the Home screen, and the
website shows the server version in the sidebar.

## What's Changed
### ✨ Features
* feat: add APP_PUSH_TITLES to turn push titles off
* feat(extension): show the extension version on the settings page
### 🔧 Other
* test(server): keep the replay suite passing on any day
* docs(tasks): close the open real-phone checks
* chore: release 0.12.0

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.11.3...v0.12.0

## Downloads
* `selfpush-v0.12.0.apk`: the Android app, signed with the Selfpush release key. Update it over the installed app.
* `selfpush-chrome.zip`: the extension (0.5.0) for Chrome, Edge and Brave (Load unpacked).
* `selfpush-firefox.xpi`: the extension (0.5.0) for Firefox, signed by Mozilla.
* `SHA256SUMS`: SHA-256 checksums of these files.
* Server image: `ghcr.io/mehyar-als/selfpush:v0.12.0` (also `:latest`), for Linux amd64 and arm64.

Turning titles off needs this server and the 0.12.0 app and 0.5.0 extension.
Older apps still show a title field, but the server drops what they type.
