package mby.selfpush.inbox

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import mby.selfpush.MainActivity
import mby.selfpush.R
import mby.selfpush.core.data.IncomingNotifier
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.InboxPush

/** Shows one notification per received push; the push ID is its tag. */
@Singleton
class SystemIncomingNotifier @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : IncomingNotifier {
    private val manager = NotificationManagerCompat.from(context)

    fun createChannel() {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.channel_incoming))
                .setDescription(context.getString(R.string.channel_incoming_description))
                .build(),
        )
    }

    override fun notify(push: InboxPush) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val text = push.preview()
        val origin = context.resources.originLabel(InboxItem(push, receivedByMe = true, sentByMe = false))
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(push.displayTitle())
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSubText(origin)
            .setWhen(push.createdAt.toEpochMilli())
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            // The app adds its own Copy and Open link actions; system suggestions would duplicate them.
            .setAllowSystemGeneratedContextualActions(false)
            .setContentIntent(openIntent(push.id))
        if (push.copyText.isNotBlank()) {
            builder.addAction(0, context.getString(R.string.push_copy), actionIntent(push.id, ACTION_COPY))
        }
        if (push.webLink() != null) {
            builder.addAction(0, context.getString(R.string.push_open_link), actionIntent(push.id, ACTION_OPEN_LINK))
        }
        manager.notify(push.id, NOTIFICATION_ID, builder.build())
    }

    override fun cancel(pushId: String) = manager.cancel(pushId, NOTIFICATION_ID)

    /**
     * Says that [count] pushes wait while the phone is still locked after a
     * reboot. It names no sender or content: none is known before the unlock.
     * Shown again with sound only when the count grows.
     */
    fun showWaiting(count: Int) {
        if (count <= 0) {
            hideWaiting()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val alert = count > shownWaiting
        shownWaiting = count
        val res = context.resources
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(res.getQuantityString(R.plurals.locked_waiting_title, count, count))
            .setContentText(context.getString(R.string.locked_waiting_text))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(!alert)
            .setContentIntent(
                PendingIntent.getActivity(
                    context, 0, Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
        manager.notify(WAITING_TAG, NOTIFICATION_ID, notification)
    }

    /** Removes the locked-phone notice; after the unlock the pushes get their own notifications. */
    fun hideWaiting() {
        shownWaiting = 0
        manager.cancel(WAITING_TAG, NOTIFICATION_ID)
    }

    @Volatile
    private var shownWaiting = 0

    private fun openIntent(pushId: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN_PUSH)
            .setIdentifier(pushId)
            .putExtra(EXTRA_PUSH_ID, pushId)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun actionIntent(pushId: String, action: String): PendingIntent {
        val intent = Intent(context, NotificationActionActivity::class.java)
            .setAction(action)
            .setIdentifier(pushId)
            .putExtra(EXTRA_PUSH_ID, pushId)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val ACTION_OPEN_PUSH = "mby.selfpush.action.OPEN_PUSH"
        const val ACTION_COPY = "mby.selfpush.action.COPY"
        const val ACTION_OPEN_LINK = "mby.selfpush.action.OPEN_LINK"
        const val EXTRA_PUSH_ID = "mby.selfpush.extra.PUSH_ID"
        private const val CHANNEL_ID = "incoming_push"
        private const val NOTIFICATION_ID = 1

        /** Push IDs are 22 letters and digits, so this tag never names a push. */
        private const val WAITING_TAG = "locked-waiting"
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal interface NotifierModule {
    @Binds
    fun incomingNotifier(notifier: SystemIncomingNotifier): IncomingNotifier
}
