package mby.selfpush.inbox

import android.app.Activity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mby.selfpush.core.data.InboxRepository
import mby.selfpush.core.data.OutboxRepository
import mby.selfpush.core.data.PushRepository
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.data.SyncOutcome
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.OutboxEntry
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.push.DistributorState
import mby.selfpush.push.PushSetup

data class InboxUiState(
    /** False until the saved inbox has been read, so the empty state does not flash. */
    val loaded: Boolean = false,
    val items: List<InboxItem> = emptyList(),
    /** Pushes this phone is sending, or that the server refused. */
    val outbox: List<OutboxEntry> = emptyList(),
    val accountDisabled: Boolean = false,
    /** A pull to refresh is running. */
    val refreshing: Boolean = false,
    /** The last refresh could not reach the server; the list is the saved copy. */
    val offline: Boolean = false,
    /** Pushes cannot wake this phone, so new ones only show up while the app is open. */
    val pushNotReady: Boolean = false,
)

private data class InboxLocal(
    val refreshing: Boolean = false,
    val offline: Boolean = false,
    val distributor: DistributorState? = null,
)

@HiltViewModel
class InboxViewModel @Inject constructor(
    sessions: SessionRepository,
    push: PushRepository,
    private val inbox: InboxRepository,
    private val outbox: OutboxRepository,
    private val pushSetup: PushSetup,
) : ViewModel() {
    private val local = MutableStateFlow(InboxLocal())

    val ui: StateFlow<InboxUiState> = combine(
        inbox.items,
        outbox.entries,
        sessions.state,
        push.status,
        local,
    ) { items, sending, session, status, local ->
        val distributor = local.distributor
        InboxUiState(
            loaded = true,
            items = items,
            outbox = sending,
            accountDisabled = (session as? SessionState.SignedIn)?.accountDisabled == true,
            refreshing = local.refreshing,
            offline = local.offline,
            pushNotReady = status.problem != null || (distributor != null && distributor !is DistributorState.Ready),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), InboxUiState())

    /** Catches up quietly and reconnects push delivery if a distributor became available. */
    fun onResume(activity: Activity) {
        viewModelScope.launch { sync() }
        viewModelScope.launch { outbox.resume() }
        viewModelScope.launch {
            val state = pushSetup.connectIfNeeded(activity)
            local.update { it.copy(distributor = state) }
        }
    }

    fun refresh() {
        if (local.value.refreshing) return
        local.update { it.copy(refreshing = true) }
        viewModelScope.launch { outbox.resume() }
        viewModelScope.launch {
            sync()
            local.update { it.copy(refreshing = false) }
        }
    }

    fun retry(key: String) {
        viewModelScope.launch { outbox.retry(key) }
    }

    fun discard(key: String) {
        viewModelScope.launch { outbox.discard(key) }
    }

    private suspend fun sync() {
        val outcome = inbox.refresh()
        local.update { it.copy(offline = outcome != SyncOutcome.DONE) }
    }
}
