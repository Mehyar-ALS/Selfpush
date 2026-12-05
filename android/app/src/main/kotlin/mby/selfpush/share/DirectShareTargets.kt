package mby.selfpush.share

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mby.selfpush.MainActivity
import mby.selfpush.R
import mby.selfpush.core.data.OutboxRepository
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.data.ShareTargets
import mby.selfpush.core.data.ShareTargetColors
import mby.selfpush.core.model.AccountDevice
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.Session
import mby.selfpush.core.model.SessionState

private const val CATEGORY = "mby.selfpush.category.SHARE"
private const val PREFIX = "direct-share:"

internal fun targetId(session: Session, target: SendTarget): String {
    val identity = "${session.server}\u0000${session.deviceId}".toByteArray(Charsets.UTF_8)
    val hash = MessageDigest.getInstance("SHA-256").digest(identity).joinToString("") { "%02x".format(it) }
    return PREFIX + hash + ":" + when (target) {
        SendTarget.AllDevices -> "all"
        is SendTarget.Device -> "device:${target.id}"
    }
}

internal fun resolveTarget(id: String, session: Session, devices: List<AccountDevice>): SendTarget? {
    if (id == targetId(session, SendTarget.AllDevices)) return SendTarget.AllDevices
    return devices.firstOrNull { id == targetId(session, SendTarget.Device(it.id, it.name)) }
        ?.let { SendTarget.Device(it.id, it.name) }
}

@Singleton
class DirectShareTargets @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val sessions: SessionRepository,
    private val outbox: OutboxRepository,
    private val colors: ShareTargetColors,
) : ShareTargets {
    private val mutex = Mutex()

    override suspend fun refresh() {
        refreshForColor()
    }

    suspend fun refreshForColor(): Boolean = mutex.withLock {
        val state = sessions.state.first()
        val signedIn = state as? SessionState.SignedIn
        val current = existing()
        if (signedIn == null || signedIn.accountDisabled) {
            remove(current.map { it.id })
            return@withLock false
        }
        val session = signedIn.session
        val ownerPrefix = targetId(session, SendTarget.AllDevices).removeSuffix("all")
        remove(current.map { it.id }.filterNot { it.startsWith(ownerPrefix) })
        val devices = outbox.otherDevices()
        if (devices == null) {
            Log.w("DirectShareTargets", "Could not refresh sharing shortcuts")
            return@withLock false
        }
        if (sessions.state.first() != signedIn) return@withLock false
        // Colors are the account's: take the server's, and send the ones chosen here.
        for ((id, color) in colors.merge(session, devices)) {
            if (outbox.setDeviceColor(id, color)) colors.sent(session, id, color)
        }
        if (sessions.state.first() != signedIn) return@withLock false
        val chosenColors = colors.colors.first()
        if (sessions.state.first() != signedIn) return@withLock false
        val max = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
        val targets = listOf(SendTarget.AllDevices) +
            devices.sortedBy { it.name.lowercase() }.map { SendTarget.Device(it.id, it.name) }
        val shortcuts = targets.take(max).mapIndexed { rank, target ->
            val name = when (target) {
                SendTarget.AllDevices -> context.getString(R.string.share_all_devices)
                is SendTarget.Device -> target.name
            }
            val icon = when (target) {
                SendTarget.AllDevices -> IconCompat.createWithResource(context, R.mipmap.ic_launcher)
                is SendTarget.Device -> shareTargetIcon(context, ShareTargetColor.fromId(chosenColors[target.id]))
            }
            ShortcutInfoCompat.Builder(context, targetId(session, target))
                .setShortLabel(name)
                .setIcon(icon)
                .setActivity(ComponentName(context, MainActivity::class.java))
                .setIntent(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW))
                .setCategories(setOf(CATEGORY))
                .setLongLived(true)
                .setRank(rank)
                .build()
        }
        val retained = shortcuts.map { it.id }.toSet()
        remove(existing().map { it.id }.filterNot { it in retained })
        val published = ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
        if (!published) {
            Log.w("DirectShareTargets", "Could not publish sharing shortcuts")
        }
        published
    }

    private fun existing(): List<ShortcutInfoCompat> = ShortcutManagerCompat.getShortcuts(
        context,
        ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or ShortcutManagerCompat.FLAG_MATCH_CACHED or
            ShortcutManagerCompat.FLAG_MATCH_PINNED,
    ).filter { it.id.startsWith(PREFIX) }

    private fun remove(ids: List<String>) {
        if (ids.isNotEmpty()) {
            ShortcutManagerCompat.removeDynamicShortcuts(context, ids)
            ShortcutManagerCompat.removeLongLivedShortcuts(context, ids)
            ShortcutManagerCompat.disableShortcuts(context, ids, null)
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal interface DirectShareModule {
    @Binds
    fun shareTargets(targets: DirectShareTargets): ShareTargets
}
