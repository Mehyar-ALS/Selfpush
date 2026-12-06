package mby.selfpush.inbox

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import mby.selfpush.core.data.DownloadStatus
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

    /** The file's download runs for the app, so it carries on and is remembered when this screen closes. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val download: StateFlow<DownloadState> = ui
        .map { (it as? PushDetailUiState.Shown)?.item?.push?.file?.id }
        .distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else downloads.status(id) }
        .map { status ->
            when (status) {
                null -> DownloadState.Idle
                DownloadStatus.Running -> DownloadState.Running
                is DownloadStatus.Saved -> DownloadState.Saved(status.uri, status.mediaType)
                DownloadStatus.Expired -> DownloadState.Expired
                is DownloadStatus.Failed -> DownloadState.Failed(status.reason)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DownloadState.Idle)

    init {
        // Showing a push is seeing it: its notification goes away.
        viewModelScope.launch { inbox.markSeen(pushId) }
    }

    fun download(file: PushFile) = downloads.start(file)

    @AssistedFactory
    interface Factory {
        fun create(pushId: String): PushDetailViewModel
    }
}
