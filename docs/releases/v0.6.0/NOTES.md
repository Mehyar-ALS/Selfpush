This release lets scripts send to your phones, sends several files at once, and keeps things working when a phone or screen goes away.

## Highlights

* Automation tokens: give a script its own token that can send notes and links, and nothing else.
* Share several files at once from any app.
* The SMS tab shows the last day's texts while the sharing phone is offline.
* Downloads keep going after you leave the screen, and saved files stay ready to open.

### Automation tokens

Before, only your devices and the website could send. Now the website's **Devices** page creates a named token for a script or service, such as a backup job that reports when it finishes. The token is shown once, with a `curl` example; it can send notes and links to your devices but cannot read anything, send files, or use any other part of the API. Pushes it sends show as "From Backup script (automation)", and **Revoke** stops it at once.

### Several files at once

Before, the share sheet took one file. Now you can share several photos or files to Selfpush, to all devices or to one through its direct-share target. Each file arrives as its own push, in the order shared; files that can't be read are left out and counted.

### SMS tab while the phone is offline

Before, the SMS tab only said the sharing phone didn't answer. Now it shows the new texts from the last 24 hours, one row per sender, and you can open and reply to them; the full conversation replaces them once the phone answers. These texts are kept encrypted with the phone's Keystore key and removed when the phone stops sharing.

### Downloads and pairing

A download keeps going when you leave its screen, and a saved file shows **Open** when you come back, until it is deleted from Downloads. When one of your devices vouches for a newly paired device, your other devices are woken to accept it straight away instead of at their next sync.

## What's Changed

### ✨ Features

* T11: automation tokens that only send, and an operations guide in https://github.com/Mehyar-ALS/Selfpush/pull/27
* feat(android): share several files at once in https://github.com/Mehyar-ALS/Selfpush/pull/26
* T12b: show the last day's shared texts while the phone doesn't answer in https://github.com/Mehyar-ALS/Selfpush/pull/28
* feat(android): keep downloading after the file's screen closes, and remember saved files in https://github.com/Mehyar-ALS/Selfpush/pull/29
* feat(server): wake the other devices when one vouches for a new device in https://github.com/Mehyar-ALS/Selfpush/pull/30

### 🔧 Other

* chore: release 0.6.0 in https://github.com/Mehyar-ALS/Selfpush/pull/31

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.5.2...v0.6.0

## Downloads

`selfpush-v0.6.0.apk` is the Selfpush Android app for Android 10 or newer. It is signed with the project's release key and updates v0.2.0 and later in place, keeping the sign-in, pairing and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it, or add the repository to Obtainium, which also keeps SMS permissions from being blocked.

Automation tokens and shared device colors need a server running v0.6.0. On start it adds a table for tokens and rebuilds the pushes table so a push can come from a token; after that, older server images refuse the database. The new [operations guide](https://github.com/Mehyar-ALS/Selfpush/blob/v0.6.0/docs/operations.md) covers TLS, secrets, recovery, revoking access and what happens if the data is wiped.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.6.0`.
