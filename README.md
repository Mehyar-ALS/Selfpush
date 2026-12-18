# Selfpush

Selfpush sends notes, links and files between your own devices through a
server you run yourself. The server stores notes and links unencrypted. Do not send passwords with it!

Paired phones can also mirror notifications and share SMS, end-to-end
encrypted.

## Download

[![Android app](https://img.shields.io/badge/Android-Download%20the%20app-047857?style=for-the-badge&logo=android&logoColor=white)](https://github.com/Mehyar-ALS/Selfpush/releases/latest)
[![Firefox add-on](https://img.shields.io/badge/Firefox-Download%20the%20add--on-047857?style=for-the-badge&logo=firefoxbrowser&logoColor=white)](https://github.com/Mehyar-ALS/Selfpush/releases/latest)
[![Chrome extension](https://img.shields.io/badge/Chrome-Download%20the%20extension-047857?style=for-the-badge&logo=googlechrome&logoColor=white)](https://github.com/Mehyar-ALS/Selfpush/releases/latest)
[![Server](https://img.shields.io/badge/Server-Set%20it%20up-047857?style=for-the-badge&logo=docker&logoColor=white)](#set-up-the-server)

Set up the server first. Then connect each device with a key from the
website's **Devices** page.

## Set up the server

You need a Linux host with Docker and Docker Compose.

1. Copy `compose.yaml` and `.env.example` from this repository to a folder on
   the host. Rename `.env.example` to `.env`.
2. In `.env`, set `APP_PUBLIC_URL` to the address people will use, for
   example `https://push.example.com`. Use HTTPS, behind a reverse proxy.
3. Start it:

   ```sh
   docker compose up -d --wait
   docker compose logs app | grep setup_code
   ```

4. Open `<APP_PUBLIC_URL>/setup`, enter the setup code, and create your
   administrator account.

To update, run `docker compose pull && docker compose up -d --wait`. The
[operations guide](docs/operations.md) covers backups, recovery and
revoking access. Every setting is in [the reference](docs/reference.md#configuration).

## Install the Android app

Needs Android 10 or newer.

1. On the phone, open the
   [latest release](https://github.com/Mehyar-ALS/Selfpush/releases/latest)
   and download the `.apk` file.
2. Open the file. Allow the install when Android asks.
3. On the website, open **Devices** and choose **Add a device**. Scan the QR
   code with the app.
4. Allow notifications.

For automatic updates, add this repository to
[Obtainium](https://github.com/ImranR98/Obtainium).

## Install the Firefox add-on

Needs Firefox 140 or newer.

1. Open the newest release with the **Firefox** button above and download
   `selfpush-firefox-v<version>.xpi`.
2. In Firefox, open `about:addons`. Click the gear icon, choose **Install
   Add-on From File…**, and pick the file.
3. On the website, open **Devices** and choose **Add a device**. Copy the key
   into the add-on's settings and choose **Connect**.
4. When Firefox asks, allow the add-on to reach your server.

To update, install the file from the newest release.

## Install the Chrome extension

Works in Chrome 137 or newer, Edge and Brave.

1. Open the newest release with the **Chrome** button above and download
   `selfpush-chrome-v<version>.zip`. Unzip it into a folder you keep. The
   browser loads the extension from that folder.
2. Open `chrome://extensions` and turn on **Developer mode**.
3. Choose **Load unpacked** and pick the folder.
4. Open the extension's **Options** and connect it with a key, as for Firefox.

To update, unzip the new release into the same folder and click **Reload** on
the extension.

## Use it

- **Website**: send notes, links and files, and see everything you sent and
  received.
- **Phone**: tap **Send** in the inbox, or share from any app to **Selfpush**.
- **Browser**: click the toolbar button to send the page or a note, or choose
  **Send files…** to send files. You can also right-click a
  link or selected text. Pushes sent to the browser show as notifications,
  and links open in a new tab.
- **Texts in the browser**: in the extension's settings, choose **Pair with a
  phone** and scan the code with the phone. When the phone shares its texts,
  new texts show as notifications, and **Texts** in the toolbar popup lets you
  read and send them. The browser can also show the phone's notifications.
- **Scripts**: create a token on the website's **Automation** page and send
  with `curl`. The page shows an example.

## Compare alternatives

See the [feature comparison](docs/comparison.md) for how Selfpush compares with
other Pushbullet alternatives.

## Build from source

```sh
(cd server && cargo test)               # Test the server
(cd server && cargo run --bin selfpush) # Start the server on http://localhost:8080
(cd android && bash ./gradlew build)    # Build the Android app
(cd extension && node --test test/)     # Test the browser extension
```

Contributors and agents: the [reference](docs/reference.md) has every
setting, route and design detail, and [releasing](docs/releasing.md) explains
how a release is made.

## License

Selfpush is licensed under the [Apache License 2.0](LICENSE). If you share a
version of Selfpush or a work based on it, keep the [NOTICE](NOTICE) file and
mark the files you changed.
