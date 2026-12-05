package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import mby.selfpush.core.model.AccountDevice
import mby.selfpush.core.model.Session

/**
 * The color each other device shows in. The server keeps one color per
 * device for the whole account; this phone keeps a copy, and a color chosen
 * here waits as unsent until [sent] says the server has it, so a sync can't
 * undo it first.
 */
@Singleton
class ShareTargetColors @Inject internal constructor(private val store: DataStore<LocalState>) {
    val colors: Flow<Map<String, String>> = store.data.map { it.shareTargetColors }

    /** Chooses [color] for [deviceId] here; it still has to be sent. */
    suspend fun set(session: Session, deviceId: String, color: String): Boolean = update(session) { current ->
        current.copy(
            shareTargetColors = current.shareTargetColors + (deviceId to color),
            unsentShareTargetColors = current.unsentShareTargetColors + deviceId,
        )
    }

    /**
     * Takes the colors the server lists for [devices], except where one chosen
     * here is still unsent. A color chosen here before colors were shared,
     * for a device the server has none for, becomes unsent so it is shared.
     * Returns the colors to send, by device.
     */
    suspend fun merge(session: Session, devices: List<AccountDevice>): Map<String, String> {
        var toSend = emptyMap<String, String>()
        update(session) { current ->
            val local = current.shareTargetColors.toMutableMap()
            val unsent = current.unsentShareTargetColors.toMutableSet()
            for (device in devices) {
                when {
                    device.id in unsent -> Unit
                    device.color != null -> local[device.id] = device.color!!
                    device.id in local -> unsent += device.id
                }
            }
            val listed = devices.map { it.id }.toSet()
            toSend = local.filterKeys { it in unsent && it in listed }
            current.copy(shareTargetColors = local, unsentShareTargetColors = unsent)
        }
        return toSend
    }

    /** The server has [color] for [deviceId]; nothing changes if another was chosen meanwhile. */
    suspend fun sent(session: Session, deviceId: String, color: String) {
        update(session) { current ->
            if (current.shareTargetColors[deviceId] != color) {
                current
            } else {
                current.copy(unsentShareTargetColors = current.unsentShareTargetColors - deviceId)
            }
        }
    }

    /** Applies [change] while [session] is still this phone's enrollment and the account is enabled. */
    private suspend fun update(session: Session, change: (LocalState) -> LocalState): Boolean {
        val original = store.data.first().session ?: return false
        if (original.deviceId != session.deviceId || original.server != session.server) return false
        var saved = false
        store.updateData { current ->
            val stored = current.session
            if (stored == null || stored.deviceId != session.deviceId || stored.server != session.server ||
                stored.sealedToken != original.sealedToken || current.accountDisabled
            ) {
                current
            } else {
                saved = true
                change(current)
            }
        }
        return saved
    }
}
