package mby.selfpush

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.model.SessionState

@HiltViewModel
class RootViewModel @Inject constructor(sessions: SessionRepository) : ViewModel() {
    val state: StateFlow<SessionState> = sessions.state
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SessionState.Loading)

}
