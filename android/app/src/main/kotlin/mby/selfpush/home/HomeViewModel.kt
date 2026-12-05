package mby.selfpush.home

import android.app.Activity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mby.selfpush.core.data.DeviceKeysRepository
import mby.selfpush.core.data.PushRepository
import mby.selfpush.core.data.OutboxRepository
import mby.selfpush.core.data.RemoveResult
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.data.ShareTargetColors
import mby.selfpush.core.data.ThemeMode
import mby.selfpush.core.data.ThemeRepository
import mby.selfpush.core.model.AccountDevice
import mby.selfpush.core.model.EncryptionStatus
import mby.selfpush.core.model.PushStatus
import mby.selfpush.core.model.Session
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.push.DistributorState
import mby.selfpush.core.push.PushRegistrar
import mby.selfpush.push.PushSetup
import mby.selfpush.share.DirectShareTargets
import mby.selfpush.share.ShareTargetColor

data class HomeUiState(
    val session: Session? = null,
    val accountDisabled: Boolean = false,
    val push: PushStatus = PushStatus(endpoint = null, registeredWithServer = false, lastHintAtMillis = null, problem = null),
    /** Null until the screen has resumed once. */
    val distributor: DistributorState? = null,
    val removing: Boolean = false,
    val removeFailed: Boolean = false,
    val devices: List<AccountDevice>? = null,
    val devicesFailed: Boolean = false,
    val shareColors: Map<String, String> = emptyMap(),
    val colorSaveFailed: Boolean = false,
    val shortcutRefreshFailed: Boolean = false,
    val encryption: EncryptionStatus? = null,
)

private data class HomeLocal(
    val distributor: DistributorState? = null,
    val removing: Boolean = false,
    val removeFailed: Boolean = false,
    val devices: List<AccountDevice>? = null,
    val devicesFailed: Boolean = false,
    val colorSaveFailed: Boolean = false,
    val shortcutRefreshFailed: Boolean = false,
    val devicesOwner: Session? = null,
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val sessions: SessionRepository,
    push: PushRepository,
    private val registrar: PushRegistrar,
    private val pushSetup: PushSetup,
    private val outbox: OutboxRepository,
    private val shareColors: ShareTargetColors,
    private val shareTargets: DirectShareTargets,
    deviceKeys: DeviceKeysRepository,
    private val themes: ThemeRepository,
) : ViewModel() {
    val theme: StateFlow<ThemeMode> = themes.theme.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ThemeMode.SYSTEM)

    fun setTheme(mode: ThemeMode) {
        viewModelScope.launch { themes.setTheme(mode) }
    }

    private val local = MutableStateFlow(HomeLocal())
    private var deviceLoad: Job? = null

    val ui: StateFlow<HomeUiState> = combine(
        sessions.state,
        push.status,
        local,
        shareColors.colors,
        deviceKeys.status,
    ) { session, status, local, colors, encryption ->
        val signedIn = session as? SessionState.SignedIn
        HomeUiState(
            session = signedIn?.session,
            accountDisabled = signedIn?.accountDisabled == true,
            push = status,
            distributor = local.distributor,
            removing = local.removing,
            removeFailed = local.removeFailed,
            devices = local.devices.takeIf { local.devicesOwner.sameEnrollment(signedIn?.session) },
            devicesFailed = local.devicesFailed && local.devicesOwner.sameEnrollment(signedIn?.session),
            shareColors = colors,
            colorSaveFailed = local.colorSaveFailed,
            shortcutRefreshFailed = local.shortcutRefreshFailed,
            encryption = encryption,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeUiState())

    /**
     * Runs on every resume: checks the credential is still valid (a revoked
     * device returns to onboarding here) and connects to the distributor if
     * the user has just installed or chosen one.
     */
    fun onResume(activity: Activity) {
        viewModelScope.launch { sessions.refresh() }
        loadDevices()
        viewModelScope.launch {
            val state = pushSetup.connectIfNeeded(activity) { refreshDistributor() }
            local.update { it.copy(distributor = state) }
        }
    }

    /** Registers with the current or default distributor. */
    fun connect(activity: Activity) {
        registrar.registerWithDefault(activity) { refreshDistributor() }
    }

    /** Opens the system picker; the screen explains the choice first. */
    fun chooseDistributor(activity: Activity) {
        registrar.pickDistributor(activity) { refreshDistributor() }
    }

    fun removeDevice() {
        if (local.value.removing) return
        local.update { it.copy(removing = true, removeFailed = false) }
        viewModelScope.launch {
            val result = sessions.removeDevice()
            local.update { it.copy(removing = false, removeFailed = result == RemoveResult.UNAVAILABLE) }
        }
    }

    fun dismissRemoveFailure() = local.update { it.copy(removeFailed = false) }

    fun loadDevices() {
        deviceLoad?.cancel()
        deviceLoad = viewModelScope.launch {
            val session = sessions.state.first() as? SessionState.SignedIn ?: return@launch
            if (session.accountDisabled) return@launch
            local.update { it.copy(devices = null, devicesFailed = false, devicesOwner = session.session) }
            val devices = outbox.otherDevices()
            val current = sessions.state.first() as? SessionState.SignedIn
            if (current == null || current.accountDisabled || !session.session.sameEnrollment(current.session)) return@launch
            local.update { it.copy(devices = devices, devicesFailed = devices == null) }
            // Picks up colors chosen on the account's other devices.
            if (devices != null) {
                try {
                    shareTargets.refresh()
                } catch (_: IOException) {
                    // The next sync tries again.
                }
            }
        }

    }

    fun setShareColor(session: Session, deviceId: String, color: ShareTargetColor) {
        viewModelScope.launch {
            val saved = try {
                shareColors.set(session, deviceId, color.id)
            } catch (_: IOException) {
                false
            }
            if (!saved) {
                local.update { it.copy(colorSaveFailed = true) }
                return@launch
            }
            val refreshed = try {
                shareTargets.refreshForColor()
            } catch (_: IOException) {
                false
            }
            if (!refreshed) {
                local.update { it.copy(shortcutRefreshFailed = true) }
            }
        }
    }

    fun dismissColorSaveFailure() = local.update { it.copy(colorSaveFailed = false) }
    fun dismissShortcutRefreshFailure() = local.update { it.copy(shortcutRefreshFailed = false) }

    private fun refreshDistributor() = local.update { it.copy(distributor = registrar.distributorState()) }
}

private fun Session?.sameEnrollment(other: Session?): Boolean =
    this != null && other != null && server == other.server && deviceId == other.deviceId
