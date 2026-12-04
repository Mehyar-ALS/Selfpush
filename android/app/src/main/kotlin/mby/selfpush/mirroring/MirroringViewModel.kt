package mby.selfpush.mirroring

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import mby.selfpush.core.data.MirrorRepository
import mby.selfpush.core.data.MirrorSettings

/** Why mirroring from this phone isn't working, or null when it is. */
enum class MirrorProblem { UNSUPPORTED, NOT_PAIRED, NO_ACCESS, NO_APPS }

enum class TestResult { POSTED, MIRRORING_OFF, NOTIFICATIONS_OFF }

data class MirroringUiState(
    val loaded: Boolean = false,
    val settings: MirrorSettings = MirrorSettings(),
    val pairedCount: Int = 0,
    val accessGranted: Boolean = false,
    val problem: MirrorProblem? = null,
)

@HiltViewModel
class MirroringViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val mirror: MirrorRepository,
    private val notifications: MirroredNotifications,
) : ViewModel() {
    private val access = MutableStateFlow(accessGranted())

    // Android 10 doesn't run notification listeners on low-RAM phones.
    val unsupported = Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q &&
        context.getSystemService(ActivityManager::class.java).isLowRamDevice

    val ui: StateFlow<MirroringUiState> = combine(mirror.settings, mirror.pairedCount, access) { settings, paired, granted ->
        val problem = when {
            unsupported -> MirrorProblem.UNSUPPORTED
            paired == 0 -> MirrorProblem.NOT_PAIRED
            settings.sendEnabled && !granted -> MirrorProblem.NO_ACCESS
            settings.sendEnabled && settings.allowedPackages.isEmpty() -> MirrorProblem.NO_APPS
            else -> null
        }
        MirroringUiState(true, settings, paired, granted, problem)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MirroringUiState())

    /** Notification access is granted in Android's settings, so check again on every return. */
    fun refreshAccess() {
        access.value = accessGranted()
    }

    fun setSend(on: Boolean) = viewModelScope.launch { mirror.setSendEnabled(on) }

    fun setSkipSilent(on: Boolean) = viewModelScope.launch { mirror.setSkipSilent(on) }

    fun setAllowActions(on: Boolean) = viewModelScope.launch { mirror.setAllowActions(on) }

    fun setShow(on: Boolean) = viewModelScope.launch { mirror.setShowFromOthers(on) }

    suspend fun sendTest(): TestResult {
        if (!mirror.settings.first().sendEnabled || !access.value) return TestResult.MIRRORING_OFF
        return if (notifications.postTest()) TestResult.POSTED else TestResult.NOTIFICATIONS_OFF
    }

    val listener: ComponentName get() = ComponentName(context, MirrorListenerService::class.java)

    private fun accessGranted() =
        context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(listener)
}
