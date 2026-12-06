This release redesigns the website, shows each phone's settings on it, lets automations send files, and tells you about pushes that wait for the first unlock after a restart.

## Highlights

* A new website layout: a sidebar with Pushes, Devices, Automation and your devices, and bottom tabs on phones.
* The Devices page shows each phone's mirroring, receiving and SMS sharing settings.
* Automation tokens can send files, not only notes and links.
* After a restart, a locked phone says how many pushes are waiting for it.
* Pushes no longer have an "opened" or unread state: received is the last step.

### A new website layout

The top bar holds the Auto, Light and Dark switch, your name and Sign out. A sidebar leads to **Pushes**, **Devices**, **Automation** and **Admin** (admins only), and lists your devices with a dot that shows which are online; on a phone these become tabs at the bottom. Each push now shows its title first, then one line with its kind, sender and time, then a short delivery summary such as "Received by Pixel 9" or "Waiting for 2 devices"; click it for each device's state. Devices is a table on wide screens and cards on phones, with Revoke inside an Actions menu that asks to confirm. Automation tokens have their own page. Every page still works without JavaScript.

### Phone settings on the Devices page

Before, you had to open each phone to see whether it mirrors notifications, shows mirrored ones from other devices or shares its texts. Now the app reports these settings to your server, and the Devices page shows them. A phone with an older app shows "Not reported yet".

### Automations can send files

Before, a file sent with an automation token was refused. Now a token can upload a file and send it as a push; it still cannot download anything. The README has a `curl` example.

### Pushes waiting after a restart

After a restart, Android keeps an app's data locked until the phone is unlocked once. With the built-in connection, Selfpush now starts before that unlock and shows "N pushes waiting for this phone". It opens them once you unlock. Nothing is read or fetched before then.

### No opened state

Swiping a notification away is enough: the app no longer reports when a push is opened, and the website no longer shows "Opened".

## What's Changed

### ✨ Features

* feat(web): redesign the website with a sidebar, Automation page and a polished push feed (e31693d)
* feat: show each device's mirroring and SMS settings on the Devices tab (e3a13fd)
* feat: let automation tokens send files (80fcbcc)
* feat(android): say that pushes wait before the first unlock after a reboot (151afa1)
* feat: drop the opened state, received is the last delivery step (12be132)

### 📝 Docs

* docs(tasks): add small ideas and record the v0.7.0 phone checks (fac0201)

### 🔧 Other

* chore: stop tracking browser-tool output (65c149d)
* chore: release 0.8.0

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.7.0...v0.8.0

## Downloads

`selfpush-v0.8.0.apk` is the Selfpush Android app for Android 10 or newer. It is signed with the project's release key and updates v0.2.0 and later in place, keeping the sign-in, pairing and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it, or let Obtainium update it.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.8.0` (amd64 and arm64). Update the server together with the app: the app reports its settings and the waiting count through endpoints that older servers don't have. The server's database update removes the stored opened times and adds device settings; it cannot be undone by running an older image.
