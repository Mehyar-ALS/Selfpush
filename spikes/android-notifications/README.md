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

Not yet run.
