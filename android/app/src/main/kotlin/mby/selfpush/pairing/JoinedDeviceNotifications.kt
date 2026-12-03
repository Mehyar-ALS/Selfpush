package mby.selfpush.pairing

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
import mby.selfpush.core.data.JoinedDeviceNotifier

/**
 * Announces every device accepted through vouching. A compromised paired
 * device could vouch for a device the user never paired; this notice is how
 * the user finds out.
 */
@Singleton
class JoinedDeviceNotifications @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : JoinedDeviceNotifier {
    private val manager = NotificationManagerCompat.from(context)

    fun createChannel() {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(context.getString(R.string.channel_paired_devices))
                .setDescription(context.getString(R.string.channel_paired_devices_description))
                .build(),
        )
    }

    override fun joined(name: String, pairedBy: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val intent = Intent(context, MainActivity::class.java)
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = context.getString(R.string.pairing_joined_text, name, pairedBy)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.pairing_joined_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        manager.notify("joined:$name:$pairedBy", NOTIFICATION_ID, notification)
    }

    companion object {
        private const val CHANNEL_ID = "paired_devices"
        private const val NOTIFICATION_ID = 2
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal interface JoinedDeviceModule {
    @Binds
    fun joinedDeviceNotifier(impl: JoinedDeviceNotifications): JoinedDeviceNotifier
}
