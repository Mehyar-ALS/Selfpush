package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import mby.selfpush.core.model.Session

@Singleton
class ShareTargetColors @Inject internal constructor(private val store: DataStore<LocalState>) {
    val colors: Flow<Map<String, String>> = store.data.map { it.shareTargetColors }

    suspend fun set(session: Session, deviceId: String, color: String): Boolean {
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
                current.copy(shareTargetColors = current.shareTargetColors + (deviceId to color))
            }
        }
        return saved
    }
}
