The first Selfpush release: a self-hosted server that sends notes and links from the web to your own phones, with sign-in, device enrollment, and account administration.

## Highlights

* Send notes and links to your phone
* Enroll and revoke your devices
* Sign in with a password or Authelia
* Administer accounts

### Send notes and links to your phone

The inbox at `/inbox` sends a note, or a link with an optional title and note, to one of your devices or to all of them. The server tells the phone through UnifiedPush that something new is waiting, and the phone then fetches it over HTTPS, so the push service never sees the content. Each recipient shows whether the push is waiting, sent, received, or opened, and other open inbox tabs update live. The server stores links and shows them, but never opens them.

### Enroll and revoke your devices

`/devices` creates a single-use key, valid for 10 minutes, as text, a QR code, and a link that opens the app. The phone exchanges it for its own credential, which you can revoke at any time. Revoking takes effect immediately, closes the device's live connections, and cancels pushes it has not received yet.

### Sign in with a password or Authelia

The server runs in one sign-in mode at a time. Local mode uses usernames and passwords, with no public registration. Authelia mode uses OpenID Connect with PKCE and has no password fallback, even while Authelia is down. An existing password account can be linked to Authelia before switching, so it keeps its devices and notes.

### Administer accounts

Administrators get an Administration page. It lists accounts, shows the server settings without secrets, and keeps an audit log. From an account's page they can disable it, sign it out everywhere, revoke its devices, and send a one-hour link invitation that attaches the owner's Authelia account to the existing account. In local mode they also create accounts, whose owners choose their own password with a setup link. Administrators cannot reset someone else's password, so they cannot take over an account.

![An account's administration page, with demo accounts](https://github.com/Mehyar-ALS/Selfpush/blob/v0.1.0/docs/releases/v0.1.0/admin-account.png?raw=true)

## What's Changed

Before this release, work was committed straight to `main`, so these lines link commits. Later releases link pull requests.

### ✨ Features

* feat: deployable server foundation with Compose, SQLite, and GHCR images in https://github.com/Mehyar-ALS/Selfpush/commit/e3d9617
* feat(android): background delivery test app and synthetic delivery test in https://github.com/Mehyar-ALS/Selfpush/commit/2e459a8 and https://github.com/Mehyar-ALS/Selfpush/commit/af8edd1
* feat: local account sign-in and setup in https://github.com/Mehyar-ALS/Selfpush/commit/d7dc7e0
* feat: device enrollment and revocable credentials in https://github.com/Mehyar-ALS/Selfpush/commit/d805041
* feat: Authelia sign-in and account linking in https://github.com/Mehyar-ALS/Selfpush/commit/4f43a97
* feat: note inbox with UnifiedPush delivery in https://github.com/Mehyar-ALS/Selfpush/commit/728cb31
* feat: link pushes and opened state in https://github.com/Mehyar-ALS/Selfpush/commit/01a6b94
* feat: account administration and link invitations in https://github.com/Mehyar-ALS/Selfpush/commit/0d65e15

### 📝 Docs

* docs: product research and implementation plans in https://github.com/Mehyar-ALS/Selfpush/commit/6e7eb4b

### 🔧 Other

* build: require Go 1.27.4 and pin build tooling and container images in https://github.com/Mehyar-ALS/Selfpush/commit/e7c144d and https://github.com/Mehyar-ALS/Selfpush/commit/18b654c
* ci: build the Android test app in every Server workflow run in https://github.com/Mehyar-ALS/Selfpush/commit/1acaef0
* chore: release 0.1.0 in https://github.com/Mehyar-ALS/Selfpush/pull/2

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/commits/v0.1.0

## Downloads

`selfpush-delivery-spike.apk` is the Android delivery test app for Android 10 or newer, including the Pixel 9. It is signed with the project's release key, and later releases update it in place. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it. A copy you built yourself or downloaded from a CI run uses a different key, so uninstall it first and enroll the phone again. Release builds connect only over HTTPS.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.1.0`. To pin it, set `APP_IMAGE` to that tag. The server code is the same as the build already running on the deployed instance, so the server does not need updating.
