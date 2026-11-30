package mby.selfpush.home

import android.app.Activity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mby.selfpush.core.data.PushRepository
import mby.selfpush.core.data.RemoveResult
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.model.PushStatus
import mby.selfpush.core.model.Session
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.push.DistributorState
import mby.selfpush.core.push.PushRegistrar

data class HomeUiState(
    val session: Session? = null,
    val accountDisabled: Boolean = false,
    val push: PushStatus = PushStatus(endpoint = null, registeredWithServer = false, lastHintAtMillis = null, problem = null),
    /** Null until the screen has resumed once. */
    val distributor: DistributorState? = null,
    val removing: Boolean = false,
    val removeFailed: Boolean = false,
)

private data class HomeLocal(
    val distributor: DistributorState? = null,
    val removing: Boolean = false,
    val removeFailed: Boolean = false,
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val sessions: SessionRepository,
    private val push: PushRepository,
    private val registrar: PushRegistrar,
) : ViewModel() {
    private val local = MutableStateFlow(HomeLocal())

    val ui: StateFlow<HomeUiState> = combine(sessions.state, push.status, local) { session, status, local ->
        val signedIn = session as? SessionState.SignedIn
        HomeUiState(
            session = signedIn?.session,
            accountDisabled = signedIn?.accountDisabled == true,
            push = status,
            distributor = local.distributor,
            removing = local.removing,
            removeFailed = local.removeFailed,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeUiState())

    /**
     * Runs on every resume: checks the credential is still valid (a revoked
     * device returns to onboarding here) and connects to the distributor if
     * the user has just installed or chosen one.
     */
    fun onResume(activity: Activity) {
        viewModelScope.launch { sessions.refresh() }
        val state = registrar.distributorState()
        local.update { it.copy(distributor = state) }
        if (state is DistributorState.Ready) {
            viewModelScope.launch {
                val status = push.status.first()
                if (status.endpoint == null || status.problem != null) connect(activity)
            }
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

    private fun refreshDistributor() = local.update { it.copy(distributor = registrar.distributorState()) }
}
