package mby.selfpush.inbox

import android.app.Activity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mby.selfpush.core.data.DownloadStatus
import mby.selfpush.core.data.FileDownloads
import mby.selfpush.core.data.InboxRepository
import mby.selfpush.core.data.OutboxRepository
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.data.ShareTargetColors
import mby.selfpush.core.data.SyncOutcome
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.OutboxEntry
import mby.selfpush.core.model.PushFile
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.SessionState
import mby.selfpush.push.PushSetup

data class InboxUiState(
    /** False until the saved inbox has been read, so the empty state does not flash. */
    val loaded: Boolean = false,
    /** The pushes [filter] lets through, newest first. */
    val items: List<InboxItem> = emptyList(),
    /** Pushes this phone is sending, or that the server refused, that [filter] lets through. */
    val outbox: List<OutboxEntry> = emptyList(),
    /** The inbox has pushes, though maybe none that [filter] lets through. */
    val hasAny: Boolean = false,
    val filter: InboxFilter = InboxFilter.All,
    val type: PushType? = null,
    /** The filters to choose from; always includes [filter]. */
    val filters: List<InboxFilter> = listOf(InboxFilter.All, InboxFilter.ThisPhone),
    /** Each other device's share color id, by device ID. */
    val colors: Map<String, String> = emptyMap(),
    /** Where saving each file stands, by file ID; missing when it was never saved here. */
    val downloads: Map<String, DownloadStatus> = emptyMap(),
    val accountDisabled: Boolean = false,
    /** A pull to refresh is running. */
    val refreshing: Boolean = false,
    /** The last refresh could not reach the server; the list is the saved copy. */
    val offline: Boolean = false,
)

private data class InboxLocal(
    val refreshing: Boolean = false,
    val offline: Boolean = false,
    val filter: InboxFilter = InboxFilter.All,
    val type: PushType? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class InboxViewModel @Inject constructor(
    sessions: SessionRepository,
    colors: ShareTargetColors,
    private val inbox: InboxRepository,
    private val outbox: OutboxRepository,
    private val pushSetup: PushSetup,
    private val downloads: FileDownloads,
) : ViewModel() {
    private val local = MutableStateFlow(InboxLocal())

    /** Download states of every file push, collected once here rather than per row. */
    private val fileStates: Flow<Map<String, DownloadStatus>> = inbox.items
        .map { items -> items.mapNotNull { it.push.file?.id } }
        .distinctUntilChanged()
        .flatMapLatest { ids ->
            if (ids.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(ids.map { id -> downloads.status(id).map { id to it } }) { pairs ->
                    pairs.mapNotNull { (id, status) -> status?.let { id to it } }.toMap()
                }
            }
        }

    private val extras = combine(colors.colors, fileStates) { c, f -> c to f }

    val ui: StateFlow<InboxUiState> = combine(
        inbox.items,
        outbox.entries,
        sessions.state,
        extras,
        local,
    ) { items, sending, session, (shareColors, files), local ->
        val me = (session as? SessionState.SignedIn)?.session?.deviceId
        val filters = InboxFeed.filters(items, me).let { if (local.filter in it) it else it + local.filter }
        InboxUiState(
            loaded = true,
            items = items.filter { InboxFeed.matches(it, local.filter, local.type) },
            outbox = sending.filter { InboxFeed.matches(it, local.filter, local.type) },
            hasAny = items.isNotEmpty() || sending.isNotEmpty(),
            filter = local.filter,
            type = local.type,
            filters = filters,
            colors = shareColors,
            downloads = files,
            accountDisabled = (session as? SessionState.SignedIn)?.accountDisabled == true,
            refreshing = local.refreshing,
            offline = local.offline,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), InboxUiState())

    fun choose(filter: InboxFilter) = local.update { it.copy(filter = filter) }

    fun chooseType(type: PushType?) = local.update { it.copy(type = type) }

    fun resetFilters() = local.update { it.copy(filter = InboxFilter.All, type = null) }

    /** Saves [file] to Downloads; the row shows its preview once it is there. */
    fun download(file: PushFile) = downloads.start(file)

    /** Opening a link from its card counts as seeing the push. */
    fun opened(id: String) {
        viewModelScope.launch { inbox.markSeen(id) }
    }

    /**
     * Catches up quietly and reconnects push delivery if a distributor became
     * available. Without one, the built-in connection delivers, so the inbox
     * has no "not set up" state; problems show on the Devices tab.
     */
    fun onResume(activity: Activity) {
        viewModelScope.launch { sync() }
        viewModelScope.launch { outbox.resume() }
        viewModelScope.launch {
            pushSetup.connectIfNeeded(activity)
        }
    }

    /** Swiped right: gone from this phone, kept everywhere else. */
    fun removeHere(id: String) {
        viewModelScope.launch { inbox.removeHere(id) }
    }

    /** Swiped left: gone from every device and the server once the time to undo passes. */
    fun deleteEverywhere(id: String) {
        viewModelScope.launch { inbox.deleteEverywhere(id) }
    }

    fun undo(id: String) {
        viewModelScope.launch { inbox.undo(id) }
    }

    fun clearHere() {
        viewModelScope.launch { inbox.clearHere() }
    }

    fun clearEverywhere() {
        viewModelScope.launch { inbox.clearEverywhere() }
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
