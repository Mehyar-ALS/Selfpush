package mby.selfpush.mirroring

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationChannelGroupCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import mby.selfpush.MainActivity
import mby.selfpush.R
import mby.selfpush.core.data.MirrorDisplay
import mby.selfpush.core.data.MirrorItem

/**
 * Shows the notifications other phones mirror to this one: one channel per
 * sending phone, so each can be silenced in Android's settings. Each copy
 * times out after a day in case its removal never arrives.
 */
@Singleton
class MirroredNotifications @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : MirrorDisplay {
    private val manager = NotificationManagerCompat.from(context)

    override fun show(sourceId: String, sourceName: String, item: MirrorItem) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val channel = channel(sourceId, sourceName)
        val pm = context.packageManager
        val icon = try {
            val size = context.resources.getDimensionPixelSize(android.R.dimen.notification_large_icon_width)
            pm.getApplicationIcon(item.pkg).toBitmap(size, size)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        // Opens the same app here when it is installed, otherwise Selfpush.
        val launch = pm.getLaunchIntentForPackage(item.pkg) ?: Intent(context, MainActivity::class.java)
        val open = PendingIntent.getActivity(
            context, item.id.hashCode(), launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = item.title ?: item.app
        val from = context.getString(R.string.mirror_from, item.app, sourceName)
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(item.text)
            .setSubText(from)
            .setLargeIcon(icon)
            .setWhen(item.postedAt)
            .setShowWhen(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setTimeoutAfter(TIMEOUT_MILLIS)
            .setGroup("mirror:$sourceId")
            .setContentIntent(open)
        item.text?.let { builder.setStyle(NotificationCompat.BigTextStyle().bigText(it)) }
        if (item.private) {
            builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            builder.setPublicVersion(
                NotificationCompat.Builder(context, channel)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(item.app)
                    .setContentText(context.getString(R.string.mirror_private, sourceName))
                    .build(),
            )
        }
        manager.notify(tag(sourceId), item.id.hashCode(), builder.build())
    }

    override fun hide(sourceId: String, id: String) = manager.cancel(tag(sourceId), id.hashCode())

    override fun hideAll() {
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .filter { it.tag?.startsWith(TAG_PREFIX) == true }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    /** Posts a sample notification here that travels the real mirroring path. */
    fun postTest(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(TEST_CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(context.getString(R.string.channel_mirror_test))
                .build(),
        )
        val notification = NotificationCompat.Builder(context, TEST_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.mirror_test_title))
            .setContentText(context.getString(R.string.mirror_test_text))
            .setAutoCancel(true)
            .setTimeoutAfter(TEST_TIMEOUT_MILLIS)
            .build()
        manager.notify(TEST_TAG, 1, notification)
        return true
    }

    private fun channel(sourceId: String, sourceName: String): String {
        manager.createNotificationChannelGroup(
            NotificationChannelGroupCompat.Builder(GROUP).setName(context.getString(R.string.channel_group_mirrored)).build(),
        )
        val id = "mirror.$sourceId"
        // Re-creating keeps the user's sound settings and updates the name if the phone was renamed.
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(id, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(context.getString(R.string.channel_mirror_from, sourceName))
                .setGroup(GROUP)
                .build(),
        )
        return id
    }

    private fun tag(sourceId: String) = TAG_PREFIX + sourceId

    companion object {
        const val TEST_CHANNEL = "mirror_test"
        private const val TEST_TAG = "mirror-test"
        private const val TAG_PREFIX = "mirror:"
        private const val GROUP = "mirrored"
        private const val TIMEOUT_MILLIS = 24L * 60 * 60 * 1000
        private const val TEST_TIMEOUT_MILLIS = 10L * 60 * 1000
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal interface MirroredNotificationsModule {
    @Binds
    fun mirrorDisplay(impl: MirroredNotifications): MirrorDisplay
}
