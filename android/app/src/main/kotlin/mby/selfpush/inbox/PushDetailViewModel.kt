package mby.selfpush.inbox

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import mby.selfpush.core.data.DownloadResult
import mby.selfpush.core.data.FileDownloads
import mby.selfpush.core.data.InboxRepository
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.PushFile
import mby.selfpush.core.model.SessionState

sealed interface PushDetailUiState {
    data object Loading : PushDetailUiState

    /** The push is not in the inbox: it was removed, or this phone is no longer a recipient. */
    data object Missing : PushDetailUiState

    data class Shown(val item: InboxItem, val myDeviceId: String) : PushDetailUiState
}

/** Saving the push's file to Downloads. */
sealed interface DownloadState {
    data object Idle : DownloadState

    data object Running : DownloadState

    data class Saved(val uri: Uri, val mediaType: String) : DownloadState

    data object Expired : DownloadState

    /** [reason] is the server's message, or null when the connection or storage failed. */
    data class Failed(val reason: String?) : DownloadState
}

@HiltViewModel(assistedFactory = PushDetailViewModel.Factory::class)
class PushDetailViewModel @AssistedInject constructor(
    @Assisted pushId: String,
    inbox: InboxRepository,
    sessions: SessionRepository,
    private val downloads: FileDownloads,
) : ViewModel() {
    val ui: StateFlow<PushDetailUiState> = combine(inbox.item(pushId), sessions.state) { item, session ->
        val me = (session as? SessionState.SignedIn)?.session?.deviceId
        if (item == null || me == null) PushDetailUiState.Missing else PushDetailUiState.Shown(item, me)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PushDetailUiState.Loading)

    private val downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val download: StateFlow<DownloadState> = downloadState.asStateFlow()

    init {
        // Showing a push is opening it.
        viewModelScope.launch { inbox.markOpened(pushId) }
    }

    fun download(file: PushFile) {
        if (downloadState.value == DownloadState.Running) return
        downloadState.value = DownloadState.Running
        viewModelScope.launch {
            downloadState.value = when (val result = downloads.save(file)) {
                is DownloadResult.Saved -> DownloadState.Saved(result.uri, result.mediaType)
                DownloadResult.Expired -> DownloadState.Expired
                // The screen closes on its own once the sign-out reaches the inbox.
                DownloadResult.SignedOut -> DownloadState.Idle
                is DownloadResult.Failed -> DownloadState.Failed(result.reason)
            }
        }
    }

    @AssistedFactory
    interface Factory {
        fun create(pushId: String): PushDetailViewModel
    }
}
