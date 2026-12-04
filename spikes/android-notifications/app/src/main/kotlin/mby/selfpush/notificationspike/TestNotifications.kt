package mby.selfpush.notificationspike

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon

/** Controlled notifications this app posts to itself, so its listener can watch them. */
object TestNotifications {
    const val CHAT_ID = 1
    const val CODE_ID = 2
    const val REPLY_KEY = "reply"
    private const val CHANNEL = "spike"
    private var revision = 0

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java).also {
        it.createNotificationChannel(NotificationChannel(CHANNEL, "Spike tests", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun replyIntent(context: Context, flags: Int): PendingIntent? = PendingIntent.getBroadcast(
        context, CHAT_ID, Intent(context, ReplyReceiver::class.java), flags or PendingIntent.FLAG_MUTABLE,
    )

    /** Posts the test chat, or updates it with the next revision. */
    fun postChat(context: Context, text: String = "Revision ${++revision}") {
        val input = RemoteInput.Builder(REPLY_KEY).setLabel("Reply").build()
        val action = Notification.Action.Builder(
            Icon.createWithResource(context, android.R.drawable.ic_menu_send),
            "Reply",
            replyIntent(context, PendingIntent.FLAG_UPDATE_CURRENT),
        ).addRemoteInput(input).setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY).build()
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("Spike chat")
            .setContentText(text)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(true)
            .addAction(action)
            .build()
        manager(context).notify(CHAT_ID, notification)
    }

    fun removeChat(context: Context) = manager(context).cancel(CHAT_ID)

    /** Cancels the chat's reply intent, as an app does when a conversation goes away. */
    fun cancelReplyIntent(context: Context) {
        replyIntent(context, PendingIntent.FLAG_NO_CREATE)?.cancel()
    }

    /** A one-time-code shape, to see whether Android redacts it for the listener. */
    fun postCode(context: Context) {
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Spike sign-in")
            .setContentText("Your verification code is 482913")
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        manager(context).notify(CODE_ID, notification)
    }
}

class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(TestNotifications.REPLY_KEY)
        EventLog.add("test chat received reply: ${text ?: "none"}")
        // Updating the notification ends the reply spinner in the shade.
        TestNotifications.postChat(context, "Replied: ${text ?: "none"}")
    }
}
