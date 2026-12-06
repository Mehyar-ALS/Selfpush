package mby.selfpush.push

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.UserManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import mby.selfpush.MainActivity
import mby.selfpush.R
import mby.selfpush.core.data.LiveUpdates
import mby.selfpush.core.data.LockedBoot
import mby.selfpush.inbox.SystemIncomingNotifier

/**
 * Selfpush's own connection to the server, for phones without a UnifiedPush
 * distributor: it keeps the live stream open in the background, so pushes
 * arrive without a separate app. Android requires a notification while it
 * runs; it sits in a silent channel the user can hide.
 */
@AndroidEntryPoint
class ConnectionService : Service() {
    // Lazy: before the first unlock the app's normal storage can't be opened.
    @Inject
    lateinit var liveUpdates: dagger.Lazy<LiveUpdates>

    @Inject
    lateinit var lockedBoot: LockedBoot

    @Inject
    lateinit var notifier: SystemIncomingNotifier

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var stream: Job? = null
    private var locked = false

    /** The first unlock after a reboot: hand over from the locked-phone watch to the full connection. */
    private val unlocked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_UNLOCKED) connect()
        }
    }
    private var unlockWatched = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel(this)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), FOREGROUND_TYPE)
        connect()
        return START_STICKY
    }

    @Synchronized
    private fun connect() {
        val userUnlocked = getSystemService(UserManager::class.java).isUserUnlocked
        if (!userUnlocked) {
            if (!unlockWatched) {
                registerReceiver(unlocked, IntentFilter(Intent.ACTION_USER_UNLOCKED))
                unlockWatched = true
            }
            if (stream?.isActive == true) return
            locked = true
            stream = scope.launch {
                // Says only how many pushes wait; returns when there is nothing to watch with.
                lockedBoot.watch { count -> notifier.showWaiting(count) }
            }
            return
        }
        if (locked) {
            locked = false
            stream?.cancel()
            notifier.hideWaiting()
        }
        if (stream?.isActive == true) return
        stream = scope.launch {
            // Returns only once signed out or the credential is refused.
            liveUpdates.get().run()
            stopSelf()
        }
    }

    override fun onDestroy() {
        if (unlockWatched) unregisterReceiver(unlocked)
        scope.cancel()
        super.onDestroy()
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.connection_notification_title))
        .setContentText(getString(R.string.connection_notification_text))
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setOngoing(true)
        .setShowWhen(false)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    companion object {
        private const val CHANNEL_ID = "connection"
        private const val NOTIFICATION_ID = 7001
        private val FOREGROUND_TYPE =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0

        /**
         * Starts the connection. Android refuses a start from the background
         * unless Selfpush may ignore battery optimization; then it starts the
         * next time the app opens. Returns whether it started.
         */
        fun start(context: Context): Boolean = try {
            context.startForegroundService(Intent(context, ConnectionService::class.java))
            true
        } catch (_: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+) is an IllegalStateException.
            false
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ConnectionService::class.java))
        }

        /** Whether Android lets the connection run while the phone is idle. */
        fun unrestricted(context: Context): Boolean =
            context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

        private fun createChannel(context: Context) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.channel_connection),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                description = context.getString(R.string.channel_connection_description)
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}
