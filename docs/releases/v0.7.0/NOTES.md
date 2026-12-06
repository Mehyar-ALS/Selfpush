This release redesigns the website and the app's inbox, and delivers pushes without a separate distributor app.

## Highlights

* A new website with Pushes, Devices and Admin tabs, and a message box at the bottom like a chat app.
* Pushes arrive over Selfpush's own connection when no UnifiedPush distributor app is installed.
* The app's inbox shows previews and can be filtered by device.
* Choose a System, Light, Dark or AMOLED black theme in the app, and Auto, Light or Dark on the website.
* Tapping an SMS notification opens that conversation in the SMS tab.

### A new website

The website opens on **Pushes**: the history, grouped by day in your own time zone, with link and image previews and a filter for the website, automations or one device. Write a note, paste a link or attach a file in the box at the bottom, choose a device and send; the history scrolls above the box and never passes behind it. **Devices** shows each device's delivery method (UnifiedPush or the Selfpush connection), when it was added, and whether it is online now or when it was last online. **Admin**, for admins only, holds the server details. The version is shown next to the name, and the account menu switches between Auto, Light and Dark. Every page still works without JavaScript.

### No distributor app needed

Before, the app needed a UnifiedPush distributor app, such as ntfy, to receive pushes. Now, without one, it keeps its own connection to your server. With a distributor installed, it uses that as before.

### Inbox, devices and themes in the app

The inbox shows link and image previews and a filter by device. **Pair devices** is now **Your devices**, grouped by pairing. The SMS tab always says which phone's texts it shows. The new theme setting offers System, Light, Dark and AMOLED black.

## What's Changed

### ✨ Features

* feat(android): redesign the inbox with previews and a device filter in https://github.com/Mehyar-ALS/Selfpush/pull/40
* feat(android): choose System, Light, Dark or AMOLED black theme in https://github.com/Mehyar-ALS/Selfpush/pull/41
* feat(android): rename Pair devices to Your devices and group devices by pairing in https://github.com/Mehyar-ALS/Selfpush/pull/42
* feat(android): deliver pushes without a distributor app in https://github.com/Mehyar-ALS/Selfpush/pull/43
* feat(android): always show which phone's texts the SMS tab shows in https://github.com/Mehyar-ALS/Selfpush/pull/39
* feat(web): Pushes, Devices and Admin tabs with a chat-style composer (ba62073)

### 🐛 Fixes

* fix(android): open tapped texts in the SMS tab and skip blanked copies (7ad9418)
* fix(android): show texts sent for other devices on Android 17 in https://github.com/Mehyar-ALS/Selfpush/pull/37
* fix(android): make the SMS problem banner's Try again readable in https://github.com/Mehyar-ALS/Selfpush/pull/36

### 📝 Docs

* docs(tasks): record the T12b and T12c phone checks and close T11 in https://github.com/Mehyar-ALS/Selfpush/pull/38
* docs(tasks): record the sent-texts phone check and the built-in connection in https://github.com/Mehyar-ALS/Selfpush/pull/45

### 🔧 Other

* ci: run each pull request once and publish APKs only with releases in https://github.com/Mehyar-ALS/Selfpush/pull/44

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.6.1...v0.7.0

## Downloads

`selfpush-v0.7.0.apk` is the Selfpush Android app for Android 10 or newer. It is signed with the project's release key and updates v0.2.0 and later in place, keeping the sign-in, pairing and the inbox. `SHA256SUMS` holds its checksum. To install, open this release on the phone while signed in to GitHub, download the APK, and open it, or add the repository to Obtainium, which also keeps SMS permissions from being blocked.

The server image for this release is `ghcr.io/mehyar-als/selfpush:v0.7.0`. Update the server together with the app.
