# Android notification-access spike (T2)

This disposable test app checks what a notification listener can do on a real
phone before T8 builds mirroring on it. It uses only platform APIs. It is not
part of the production app, and it never sends anything off the phone.

It shows:

- whether listener access is granted and the listener is connected, and
  whether the phone is a low-RAM device;
- each notification posted, updated and removed, with the removal reason, and
  the snapshot taken when the listener connects;
- the active notifications, with **Dismiss** and, where an action takes text,
  **Reply**.

Only this app's own test notifications and those posted from adb
(`com.android.shell`) are shown with their text. For every other app the
screen and logcat show only the package, a hash of the key, lengths, flags and
the kind of each action, never the content (`Facts.kt`, tested in
`FactsTest.kt`). A reply to another app's notification sends real text to that
conversation, so the app asks first; use a chat with yourself.

## Build and run

```sh
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
# Grant access without the settings screen, and revoke it again:
adb shell cmd notification allow_listener mby.selfpush.notificationspike/.SpikeListener
adb shell cmd notification disallow_listener mby.selfpush.notificationspike/.SpikeListener
# A notification from another package, with synthetic text:
adb shell cmd notification post -S bigtext -t 'Shell sign-in' code 'Your verification code is 482913'
adb logcat -s NotifSpike
```

## Checks

1. Grant access; the listener connects and logs a snapshot.
2. Post, update and remove the test chat: posted, updated, removed
   (app-cancelled).
3. Swipe the test chat away: removed (user-dismissed). **Dismiss** in the app:
   removed (listener-cancelled).
4. **Reply** to the test chat: the reply arrives and the chat updates.
5. **Reply through a cancelled action**: reported as expired, nothing sent.
   **Reply** or **Dismiss** after the notification is gone: reported as
   missing.
6. Post the one-time-code notification from the app and from adb: record
   whether the listener sees the code or redacted text (Android 15 and newer).
7. A messaging app: record whether a reply action with text input is offered,
   and reply in a chat with yourself.
8. Revoke access: the listener disconnects; grant it again and use **Ask Android
   to reconnect the listener**.
9. Reboot: the listener reconnects by itself and takes a new snapshot.

## Results

Galaxy S20 FE (SM-G780F), Android 17, 2026-12-04, access granted with adb:

| Check | Result |
| --- | --- |
| 1. Connect | Connected at once and listed a snapshot of the 9 active notifications. |
| 2. Post, update, remove | `posted`, `updated` (same key), `removed (app-cancelled)`; adb-posted notifications behave the same. Android adds its own group summary (`g:Aggregate_AlertingSection`) once an app has several notifications; it is reported as a separate notification with no title or text. |
| 3. Dismiss | **Dismiss** in the app: `removed (listener-cancelled)`. A swipe in the shade works as expected (checked by the owner). |
| 4. Reply | Sent; the test app received the text and updated its notification. |
| 5. Stale action | The cancelled reply intent is reported as expired and nothing is sent. A missing notification is rejected before anything is sent (in code; not separately triggered). |
| 6. One-time codes | Not redacted: the listener read "Your verification code is 482913" from both the app and adb. This phone does not seem to run the Android 15 OTP redaction for listeners, so mirrored notifications can carry codes here. |
| 7. Messaging app | The SMS app (`com.android.messaging`) offers one reply action with text input. Its action opens an activity rather than sending a broadcast, and Android 17 blocked the first try (`Background activity launch blocked`). Sending with `ActivityOptions.setPendingIntentBackgroundActivityStartMode(MODE_BACKGROUND_ACTIVITY_START_ALLOWED)` while the test app was in front worked: the reply SMS reached the Pixel 9 and the app updated its notification. |
| 8. Revoke and regrant | `disconnected` at once on revoke; regranting reconnected without a rebind request and took a new snapshot. |
| 9. Reboot | After a restart both listeners (this app and Selfpush) were bound again within the first minute and received notifications, without either app being opened. |

Every notification, including the test app's own, reported visibility `private`: that is Android's default when an app doesn't set one, so "private" means "hide the content on a locked screen", not "sensitive". The listener sees no difference between a sensitive message and an ordinary one.

Not run: the Pixel 9 as a listener; the owner closed T2 with the S20 FE results.

For T9: a reply action that opens an activity only works while Selfpush is in front, because Android lets an app start activities from the background only in narrow cases. A reply sent from another phone arrives while Selfpush is in the background, so it can drive broadcast and service actions (most chat apps) but not activity ones like this SMS app's; T9 must detect those (`PendingIntent.isActivity`, API 31) and report them as unsupported instead of failing silently.
