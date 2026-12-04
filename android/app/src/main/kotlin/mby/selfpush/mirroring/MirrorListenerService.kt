package mby.selfpush.mirroring

import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mby.selfpush.core.data.MirrorRepository
import mby.selfpush.core.data.NotificationFacts

/**
 * Watches this phone's notifications once the user grants notification
 * access. It only reads and queues: the mirroring rules and the sending live
 * in [MirrorRepository], and the network work runs in a worker.
 */
@AndroidEntryPoint
class MirrorListenerService : NotificationListenerService() {
    @Inject
    lateinit var mirror: MirrorRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Keeps the queue in the order Android reported the changes.
    private val order = Mutex()
    private var settingsJob: Job? = null
    private val labels = HashMap<String, String>()

    override fun onListenerConnected() {
        // A snapshot on every connect, and whenever what may be mirrored changes,
        // so a removal missed while disconnected can't leave a stale copy behind.
        settingsJob?.cancel()
        settingsJob = scope.launch {
            mirror.settings
                .map { Triple(it.sendEnabled, it.allowedPackages, it.skipSilent) }
                .distinctUntilChanged()
                .collect { resync() }
        }
    }

    override fun onListenerDisconnected() {
        settingsJob?.cancel()
        settingsJob = null
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap) {
        val facts = facts(sbn, rankingMap)
        scope.launch { order.withLock { mirror.observed(facts, packageName) } }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap, reason: Int) {
        val key = sbn.key
        scope.launch { order.withLock { mirror.gone(key) } }
    }

    private suspend fun resync() {
        val ranking = currentRanking
        val active = try {
            activeNotifications.orEmpty().map { facts(it, ranking) }
        } catch (_: SecurityException) {
            // Access was withdrawn between the connect and this read.
            return
        }
        order.withLock { mirror.resync(active, packageName) }
    }

    private fun facts(sbn: StatusBarNotification, rankingMap: RankingMap?): NotificationFacts {
        val n = sbn.notification
        val extras = n.extras
        val ranking = Ranking().takeIf { rankingMap?.getRanking(sbn.key, it) == true }
        // The user can make a channel's notifications private or hidden on the lock screen.
        val override = ranking?.channel?.lockscreenVisibility ?: NO_OVERRIDE
        val silent = ranking != null && ranking.importance <= NotificationManager.IMPORTANCE_LOW
        return NotificationFacts(
            key = sbn.key,
            packageName = sbn.packageName,
            appName = label(sbn.packageName),
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString(),
            postedAtMillis = sbn.postTime,
            ongoing = sbn.isOngoing,
            groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            silent = silent,
            visibility = if (override != NO_OVERRIDE) minOf(override, n.visibility) else n.visibility,
            isTest = sbn.packageName == packageName && n.channelId == MirroredNotifications.TEST_CHANNEL,
        )
    }

    private fun label(pkg: String): String = synchronized(labels) {
        labels.getOrPut(pkg) {
            try {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
            } catch (_: PackageManager.NameNotFoundException) {
                pkg
            }
        }
    }

    private companion object {
        /** Ranking.VISIBILITY_NO_OVERRIDE, named only from API 31; the value is older. */
        const val NO_OVERRIDE = -1000
    }
}
