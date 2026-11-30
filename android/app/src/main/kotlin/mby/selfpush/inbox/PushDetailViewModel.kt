package mby.selfpush.inbox

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import mby.selfpush.core.data.InboxRepository
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.SessionState

sealed interface PushDetailUiState {
    data object Loading : PushDetailUiState

    /** The push is not in the inbox: it was removed, or this phone is no longer a recipient. */
    data object Missing : PushDetailUiState

    data class Shown(val item: InboxItem, val myDeviceId: String) : PushDetailUiState
}

@HiltViewModel(assistedFactory = PushDetailViewModel.Factory::class)
class PushDetailViewModel @AssistedInject constructor(
    @Assisted pushId: String,
    inbox: InboxRepository,
    sessions: SessionRepository,
) : ViewModel() {
    val ui: StateFlow<PushDetailUiState> = combine(inbox.item(pushId), sessions.state) { item, session ->
        val me = (session as? SessionState.SignedIn)?.session?.deviceId
        if (item == null || me == null) PushDetailUiState.Missing else PushDetailUiState.Shown(item, me)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PushDetailUiState.Loading)

    init {
        // Showing a push is opening it.
        viewModelScope.launch { inbox.markOpened(pushId) }
    }

    @AssistedFactory
    interface Factory {
        fun create(pushId: String): PushDetailViewModel
    }
}
