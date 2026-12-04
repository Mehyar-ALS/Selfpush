package mby.selfpush.notificationspike

import android.app.Notification
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class SpikeListener : NotificationListenerService() {
    private val known = mutableSetOf<String>()

    override fun onListenerConnected() {
        instance = this
        val active = activeNotifications.orEmpty()
        synchronized(known) {
            known.clear()
            active.forEach { known += it.key }
        }
        EventLog.add("connected; snapshot of ${active.size} active")
        active.forEach { EventLog.add("  snapshot ${describe(it)}") }
    }

    override fun onListenerDisconnected() {
        instance = null
        EventLog.add("disconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val verb = synchronized(known) { if (known.add(sbn.key)) "posted" else "updated" }
        EventLog.add("$verb ${describe(sbn)}")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap, reason: Int) {
        synchronized(known) { known.remove(sbn.key) }
        EventLog.add("removed (${Facts.removalReason(reason)}) ${describe(sbn)}")
    }

    fun active(): List<StatusBarNotification> = activeNotifications.orEmpty().toList()

    fun dismiss(key: String): String {
        if (active().none { it.key == key }) return "missing: the notification is gone"
        cancelNotification(key)
        return "dismissed"
    }

    /** Replies through the first action that takes text input, as T9 would. */
    fun reply(key: String, text: String): String {
        val sbn = active().firstOrNull { it.key == key } ?: return "missing: the notification is gone"
        val action = replyAction(sbn.notification) ?: return "unsupported: no reply action"
        return send(action, text)
    }

    fun describe(sbn: StatusBarNotification) = Facts.describe(seen(sbn), packageName)

    companion object {
        @Volatile
        var instance: SpikeListener? = null

        fun replyAction(notification: Notification): Notification.Action? =
            notification.actions?.firstOrNull { !it.remoteInputs.isNullOrEmpty() }

        fun send(action: Notification.Action, text: String): String {
            val inputs = action.remoteInputs ?: return "unsupported: no reply action"
            val listener = instance ?: return "failed: listener not connected"
            val intent = Intent()
            val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
            RemoteInput.addResultsToIntent(inputs, intent, results)
            RemoteInput.setResultsSource(intent, RemoteInput.SOURCE_FREE_FORM_INPUT)
            // Some apps reply through an activity. Since Android 14 the sender must
            // allow it to start; Android still blocks it unless this app is in front.
            val options = if (Build.VERSION.SDK_INT >= 34) {
                ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                    .toBundle()
            } else {
                null
            }
            val kind = when {
                Build.VERSION.SDK_INT < 31 -> "unknown"
                action.actionIntent.isActivity -> "activity"
                action.actionIntent.isBroadcast -> "broadcast"
                action.actionIntent.isForegroundService || action.actionIntent.isService -> "service"
                else -> "unknown"
            }
            return try {
                action.actionIntent.send(listener, 0, intent, null, null, null, options)
                "sent ($kind)"
            } catch (_: PendingIntent.CanceledException) {
                "expired: the app cancelled the action"
            } catch (e: RuntimeException) {
                "failed: ${e.javaClass.simpleName}"
            }
        }

        fun seen(sbn: StatusBarNotification): Seen {
            val n = sbn.notification
            val extras = n.extras
            return Seen(
                packageName = sbn.packageName,
                key = sbn.key,
                title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                    ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString(),
                ongoing = sbn.isOngoing,
                groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
                visibility = n.visibility,
                category = n.category,
                actions = n.actions.orEmpty().map {
                    SeenAction(it.title?.toString(), it.remoteInputs?.size ?: 0, it.semanticAction)
                },
            )
        }
    }
}
