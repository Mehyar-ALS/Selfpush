package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.DeviceSettingsReport
import mby.selfpush.core.network.SelfpushApi

/** Tells the server this device's mirroring and SMS choices during sync. */
interface SettingsReport {
    /** Sends the current choices if the server doesn't have them yet. Safe to repeat. */
    suspend fun report()
}

/**
 * Reports a summary of the choices this phone keeps end-to-end encrypted, so
 * the website's Devices tab can show them: whether it mirrors its
 * notifications and from how many apps, whether it shows other devices'
 * notifications, and whether it shares its SMS. Nothing else leaves the phone.
 */
@Singleton
class DeviceSettingsReporter @Inject internal constructor(
    private val store: DataStore<LocalState>,
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
) : SettingsReport {
    private val lock = Mutex()

    /** The choices as they are now; null while signed out. */
    private val current: Flow<DeviceSettingsReport?> = store.data.map { it.settingsReport() }.distinctUntilChanged()

    /** Reports every change while it runs; a failed report goes again at the next sync. */
    suspend fun reportChanges() {
        current.filterNotNull().collect { report() }
    }

    override suspend fun report() = lock.withLock {
        val state = store.data.first()
        val deviceId = state.session?.deviceId ?: return@withLock
        val report = state.settingsReport() ?: return@withLock
        if (report == state.reportedSettings) return@withLock
        val result = sessions.authenticated { api.putDeviceSettings(it, deviceId, report) }
        if (result is ApiResult.Success) {
            store.updateData { if (it.session?.deviceId == deviceId) it.copy(reportedSettings = report) else it }
        }
    }
}

internal fun LocalState.settingsReport(): DeviceSettingsReport? {
    if (session == null) return null
    return DeviceSettingsReport(
        mirror = mirror.sendEnabled,
        mirrorApps = mirror.allowedPackages.size,
        receiveMirrored = mirror.showFromOthers,
        shareSms = sms.shareEnabled,
    )
}
