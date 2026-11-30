# Android background-delivery spike

This disposable test app measures the entire path: a UnifiedPush notification
wakes the app, WorkManager fetches the referenced item from the relay, and the
app posts a local notification. It is not part of the production server or
Android client.

The spike uses the UnifiedPush Android connector 3.3.6, WorkManager 2.12.0,
Android Gradle Plugin 9.5.3, Gradle 9.9.2, and AGP's built-in Kotlin support.
It targets API 36 for this first build. Retest with `compileSdk` and
`targetSdk` 37 when the API 37 SDK and a target device are available; this
build does not verify Android 17's local-network permission behavior.

## Test with the website and phone

After the website runs this version and the updated debug APK is installed:

1. Open the website's `/delivery-test` page on the phone.
2. In the spike app, save the website's HTTPS origin as the relay URL and use
   the public token shown on the page. Select a UnifiedPush distributor such as
   ntfy, register, and grant notification permission.
3. Copy the push endpoint from the app, switch back to the website, paste it,
   and select **Send test push**. Keep the endpoint private.
4. Look for **Fetched from relay: Delivery check** in notifications. Reopen the
   app to refresh its last event and fetched item, and compare the event time
   with the test.

The website serves one fixed synthetic fixture; it does not create a durable
product inbox. The browser sends the unencrypted item ID directly to the
distributor's HTTPS endpoint, without sending the endpoint to Selfpush. The
distributor must permit browser cross-origin publishing. A send confirmation
means the distributor accepted the hint, not that the phone received it.
On 2026-11-26 this path worked on a physical phone in normal state, after
screen-off, after a network change, and after reboot (first push after reboot
took a couple of minutes; otherwise seconds). Sustained Doze is still untested.

The test token is public, not authentication. Never use personal data or a
production credential in this spike. Unencrypted hints are accepted only as
item references; the app validates the ID and fetches from its configured relay.

## Test device enrollment

After the website runs a version with device enrollment and the updated debug
APK is installed:

1. On the phone's browser, sign in to the website, open **Manage devices**, and
   select **Generate enrollment key**.
2. Tap **Open in the Selfpush app**. The app fills in the server and key and
   shows which server the link points to. Alternatively, type the website's
   HTTPS address and the key shown on the page. Check the device name, then tap
   **Enroll this device**. Reload the website's devices page; the phone is listed.
3. Tap **Check connection**; the app reports the signed-in username.
4. Run the delivery test above. While enrolled, the app fetches the item from
   the enrolled server with its own device credential, not the public token.
5. Revoke the phone on the website, then tap **Check connection** again. The app
   reports the revocation and removes the enrollment. **Forget enrollment**
   revokes the device on the server and removes it from the phone.

The device credential is encrypted with a non-exportable Android Keystore key
and excluded from backups. If an enrollment response is lost, the key is already
used: revoke any new device listed on the website and generate a new key. Phone
camera apps often ignore `selfpush://` QR codes, so use the link on the phone or
type the key.

## Test notes from the inbox

After the website runs a version with the inbox and the updated debug APK is
installed over the old one (the enrollment is kept):

1. With the phone enrolled, tap **Select distributor and register**. The app
   sends its push endpoint to the server and shows **Push registered with
   server**; the website's devices page shows **Push registered.** An endpoint
   saved before enrollment is sent right after enrolling, and endpoint changes
   are sent again automatically.
2. On the website, open **Inbox**, write a note, choose the phone, and select
   **Send**.
3. The phone shows a notification with the note's title (or **Note**) and body.
   The inbox shows **Received by device** for the phone, and other open inbox
   tabs update without reloading.

The server sends only an unencrypted note ID to the distributor. The app
fetches the note from its enrolled server with its device credential and
ignores note IDs while not enrolled. Unregistering removes the endpoint from
the server. The delivery test above keeps working alongside this.

## Alternative: run the LAN relay

Use synthetic content only. The relay is in-memory, expires items after one
hour, caps storage at 100 items, and requires a bearer token. For testing, the
relay and the app both default to the public, hardcoded test token
`selfpush-delivery-spike-test-token-not-secret`, so no token setup is needed.
Anyone who reads this repository knows that token. The debug build permits
cleartext HTTP for the private-LAN relay, so the token and item content are
also visible to other devices on that LAN. Release builds do not permit
cleartext. Never expose the relay to the public internet or reuse a production
credential. To use your own token instead, set `RELAY_TOKEN` (32+ characters)
before starting the relay and enter the same value in the app.

From the repository root, in any terminal:

```sh
go run ./spikes/android-delivery/relay -addr 0.0.0.0:8787
```

Find the computer's private LAN IPv4 address and verify the relay:

```sh
curl http://127.0.0.1:8787/healthz
```

## App names and packages

The app is called **Selfpush** (package `mby.selfpush`, set once as
`selfpush.applicationId` in `gradle.properties`). Debug builds, whether built
locally or by CI, are a separate app called **Selfpush Debug**
(`mby.selfpush.debug`), so both can be installed on one phone. Each has its own
enrollment. When both are installed, Android asks which one should open a
`selfpush://enroll` link. Releases up to v0.1.0 used the package
`io.selfpush.deliveryspike` and the name "Selfpush Delivery Spike"; that app is
not updated any more, so uninstall it.

## Install a release

Releases v0.1.0 and v0.1.1 shipped this spike. From v0.2.0, `selfpush.apk` on
the repository's **Releases** page is the production app in `android/`. It
uses the same package and key, so it replaces the spike in place; enroll the
phone again afterwards. Each release has `selfpush.apk`, signed with the
project's release key, and `SHA256SUMS`. Open the release on the phone
(signed in to GitHub), download the APK, and open it; allow installs from the
browser when asked. Later releases update it in place.

Release builds allow only HTTPS connections, so use them with the deployed
server. For the plain-HTTP LAN relay below, use a debug build.

## Download a CI build

Every run of the `Server` workflow builds Selfpush Debug next to the
container image. Open the run in GitHub Actions, download the
`selfpush-debug-<commit>` artifact, and unzip it. Install the APK with
`adb install -r selfpush-debug-<short-commit>.apk`, or copy it to the phone
and open it there (allow installs from that app when asked). The build is
universal: it has no native code and installs on Android 10 or newer,
including a Pixel 9. The run summary lists the APK's SHA-256 and its signing
certificate.

Android installs an update only if it is signed with the same key as the
installed app. Debug builds use `~/.android/debug.keystore` (on Windows,
`%USERPROFILE%\.android\debug.keystore`). For CI builds to update a debug
copy you built yourself, store that keystore as the
`ANDROID_DEBUG_KEYSTORE_BASE64` repository secret. From PowerShell on the
computer that built the installed app:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\.android\debug.keystore")) |
  gh secret set ANDROID_DEBUG_KEYSTORE_BASE64 -R Mehyar-ALS/Selfpush
```

Without the secret, each CI build is signed with a new key: uninstall Selfpush
Debug before installing it, which removes its enrollment. The release app is
not affected. Debug keys use the public default passwords, so the keystore
file itself is the secret; keep it off shared machines.

## Build and install

Install JDK 17+, Android SDK Platform 36, and Android SDK Build Tools 36.1.0.
From a terminal (use `./gradlew` instead of `gradlew.bat` outside Windows):

```sh
cd spikes/android-delivery
gradlew.bat assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Install and configure the ntfy Android app as the phone's UnifiedPush
distributor. In the spike app, enter `http://<computer-LAN-IP>:8787`; the
token field is prefilled with the test token. Select the distributor and
register. Grant notification permission. The displayed push endpoint is
secret; copy it only for this test.

Create a synthetic durable item on the relay. Run the `curl` commands from
Command Prompt, Git Bash, or a Unix shell; Windows PowerShell 5.1 mangles the
JSON quotes.

```sh
curl -X POST http://127.0.0.1:8787/v1/items -H "Authorization: Bearer selfpush-delivery-spike-test-token-not-secret" -H "Content-Type: application/json" -d "{\"title\":\"Delivery check\",\"body\":\"Synthetic item fetched after wake\"}"
```

Copy the returned `id`, then publish a hint containing only that item ID to
the endpoint returned by the ntfy distributor:

```sh
curl -X POST "<UnifiedPush endpoint>" -H "Content-Type: application/json" -d "{\"item_id\":\"<id>\"}"
```

The app must receive the push, fetch `/v1/items/<id>` from the relay with its
bearer token, and show the fetched item in the app and as a local notification.
Use the ntfy distributor's configured server. If its endpoint does not accept
the direct publish above, use that distributor/server's supported test-publish
path rather than weakening Android TLS or authentication.

## Test matrix

Run each case repeatedly on a Pixel and a non-Pixel phone, using the same
synthetic item/push procedure. Keep the screen on/off, distributor, network,
and app battery-optimization settings recorded. Do not exempt the app from
battery optimization unless the case explicitly tests that setting.

| Case | Setup | Record |
|---|---|---|
| Baseline | App open, stable Wi-Fi | Push, fetch, and notification timestamps |
| Screen off | Screen off for at least 15 minutes | Delivery/fetch result and latency |
| Doze | Force idle with `adb shell dumpsys deviceidle force-idle` | Result, then exit with `adb shell dumpsys deviceidle unforce` |
| Swiped away | Swipe app from recents; do not force-stop | Result and latency |
| Reboot | Reboot, wait for network/distributor, do not open spike first | Whether registration and fetch recover |
| Network change | Wi-Fi to mobile data and back, where available | Delivery/fetch result and reconnect behavior |
| Force-stop | `adb shell am force-stop mby.selfpush.debug` (or `mby.selfpush` for a release) | Expected: no guaranteed delivery until user relaunches |
| Android 17 LAN permission | Target API 37; grant, deny, then revoke local-network access | Permission prompt, relay reachability, and recovery after grant |

Record device model, Android release/build, date, distributor/server version,
app build, network type, battery policy, case, and observed result. Don't record
push endpoint URLs, bearer tokens, notification content, or personal data.

No physical Android device is required to build the app or test the relay, but
the T1 acceptance decision depends on real-device results. Do not mark T1
complete or select a production transport based on emulator-only results.
