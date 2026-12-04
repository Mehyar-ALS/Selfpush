# Android SMS spike (T12)

This disposable test app checks what an app that isn't the default SMS app
can do with the SMS permissions before T12 builds SMS sharing on them. It uses
only platform APIs, is not part of the production app, and never sends
anything off the phone except the one test SMS you ask it to send.

It shows only counts, dates, lengths and SIM ids: never a message's text, a
number or a contact name. A sender appears as a short hash.

## Build and run

```sh
./gradlew assembleDebug
# Install it the way a user would, from a file, to see Android's restrictions:
adb push app/build/outputs/apk/debug/app-debug.apk /sdcard/Download/selfpush-sms-spike.apk
# then open it from the Files app. `adb install` skips the restrictions.
adb logcat -s SmsSpike
```

## Checks

1. Ask for the SMS, contacts and phone permissions; record what Android shows.
2. Count the history: messages by type, conversations, dates, SIMs, MMS, and
   how long reading takes.
3. Count how many senders have a contact name.
4. List the SIMs.
5. Receive an SMS: it is reported at once, and the default SMS app stores it.
6. Send a test SMS to one of your own numbers, from a chosen SIM: record the
   sent and delivered results, and whether Android stores it as sent.

## Results

Galaxy S20 FE (SM-G780F) on LineageOS 24 (Android 17), two SIMs, default SMS
app `com.android.messaging`, 2026-12-04:

| Check | Result |
| --- | --- |
| 1. Permissions | Installed from a file (`packageSource=3`), the SMS permissions are **blocked as restricted settings**: Android shows a warning and refuses them, while contacts and phone state are granted normally. After **Settings › Apps › the app › ⋮ › Allow restricted settings**, the normal prompts appear and all were granted. Selfpush installed from GitHub will meet the same block, and the same one for notification access; an installer app such as F-Droid or Obtainium is exempt (not yet tried). |
| 2. History | 23 SMS (22 received, 1 sent) in 9 conversations, over 24 days, on both SIMs; no MMS. Read in 38 ms. The phone keeps only what is on it: Pushbullet showed older messages from its own copy. |
| 3. Contact names | 3 of the 10 recent senders have a name; looked up in 53 ms. |
| 4. SIMs | Two active (ids 1 and 2); id 1 (UK) is the default for SMS. Both send over IMS (SMS over 4G) through LineageOS's IMS stack. |
| 5. Receive | Reported as it arrived, with its SIM id; the default SMS app had stored it within 5 seconds. |
| 6. Send | From both SIMs: sent and delivered OK, stored as sent on the chosen SIM (so it shows in the phone's own SMS app), and received on the Pixel 9. Earlier tries went to a mistyped number: Three rejected them over IMS with RP-Cause 21 and TP-FCS 0xC3 (invalid SME address), reported to the app as error 108 (`RESULT_RIL_SYSTEM_ERR`), while the German network reported one as delivered to that number. So a delivery report doesn't prove the right person got it, and error 108 can mean an invalid number, not a phone fault. |

A content observer on the SMS store reported the store's changes during the
test send. Whether it also reports changes made in the phone's own SMS app
(a text sent from there) was not checked.
