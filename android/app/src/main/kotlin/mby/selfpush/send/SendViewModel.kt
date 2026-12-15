package mby.selfpush.send

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mby.selfpush.core.data.OutboxRepository
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.model.AccountDevice
import mby.selfpush.core.model.OutgoingFile
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.model.parseSharedText
import mby.selfpush.core.model.sharedFilePush
import mby.selfpush.core.model.tooLong
import mby.selfpush.share.SharedFiles

data class SendUiState(
    /** The other devices, or null while they load or when they could not be loaded. */
    val devices: List<AccountDevice>? = null,
    val devicesFailed: Boolean = false,
    val accountDisabled: Boolean = false,
    /** False when the server leaves titles off pushes; the title field is not shown. */
    val titles: Boolean = true,
    val target: SendTarget = SendTarget.AllDevices,
    /** The app's copies of the attached files, in the order picked. */
    val files: List<OutgoingFile> = emptyList(),
    /** Picked files still being copied. */
    val attaching: Int = 0,
    /** Picked files that could not be read, from the last pick. */
    val unreadable: Int = 0,
    /** Attached files that were cleaned up while the screen stayed open; they are taken off. */
    val lostFiles: Boolean = false,
    val sending: Boolean = false,
    /** Everything is queued; the screen closes. */
    val queued: Boolean = false,
)

/**
 * Writing a push in the app: a note or link, any number of files, or both.
 * Like a share, sending only queues it: the outbox uploads it.
 */
@HiltViewModel
class SendViewModel @Inject constructor(
    private val sessions: SessionRepository,
    private val outbox: OutboxRepository,
    private val shared: SharedFiles,
) : ViewModel() {
    private val state = MutableStateFlow(SendUiState())
    val ui: StateFlow<SendUiState> = state.asStateFlow()

    // Text fields read these straight away, so typing never lags behind a flow.
    var title by mutableStateOf("")
    var body by mutableStateOf("")

    init {
        viewModelScope.launch {
            val session = sessions.state.first() as? SessionState.SignedIn
            state.update {
                it.copy(accountDisabled = session?.accountDisabled == true, titles = session?.session?.pushTitles != false)
            }
        }
        viewModelScope.launch {
            val devices = outbox.otherDevices()?.sortedBy { it.name.lowercase() }
            state.update { it.copy(devices = devices, devicesFailed = devices == null) }
        }
    }

    /** What would be sent now. */
    val pushes: List<OutgoingPush>
        get() = composedPushes(if (state.value.titles) title else "", body, state.value.files)

    /** True when there is anything to discard on leaving. */
    val hasDraft: Boolean
        get() = title.isNotBlank() || body.isNotBlank() || state.value.files.isNotEmpty() || state.value.attaching > 0

    val tooLong: Boolean
        get() = pushes.any { it.tooLong }

    val canSend: Boolean
        get() = state.value.let { !it.accountDisabled && it.attaching == 0 && !it.sending && !it.queued } &&
            pushes.isNotEmpty() && !tooLong

    fun choose(target: SendTarget) = state.update { it.copy(target = target) }

    /** Copies the picked files into the app; one that can't be read is left out and counted. */
    fun attach(uris: List<Uri>) {
        val picked = uris.distinct()
        if (picked.isEmpty()) return
        state.update { it.copy(attaching = it.attaching + picked.size, unreadable = 0, lostFiles = false) }
        viewModelScope.launch {
            for (uri in picked) {
                val copy = shared.copy(uri)
                state.update {
                    it.copy(
                        attaching = it.attaching - 1,
                        files = if (copy != null) it.files + copy else it.files,
                        unreadable = if (copy == null) it.unreadable + 1 else it.unreadable,
                    )
                }
            }
        }
    }

    fun remove(file: OutgoingFile) {
        state.update { it.copy(files = it.files - file) }
        shared.discard(file)
    }

    fun send() {
        if (!canSend) return
        // The outbox deletes copies no send has claimed after an hour; a screen left open that long may have lost some.
        val current = state.value
        val kept = current.files.filter { File(it.path).exists() }
        if (kept.size != current.files.size) {
            state.update { it.copy(files = kept, lostFiles = true) }
            return
        }
        val pushes = pushes
        state.update { it.copy(sending = true, lostFiles = false, unreadable = 0) }
        viewModelScope.launch {
            var queued = true
            for (push in pushes) {
                if (!outbox.send(push, current.target)) {
                    queued = false
                    break
                }
            }
            state.update { it.copy(sending = false, queued = queued, files = if (queued) emptyList() else it.files) }
        }
    }

    override fun onCleared() {
        // A send still being stored may need the copies; the outbox removes them later if not.
        if (!state.value.sending) state.value.files.forEach(shared::discard)
    }
}

/**
 * One push per file, with the title and text on the first; without files,
 * the text becomes a note, or a link when it is one web address.
 */
internal fun composedPushes(title: String, body: String, files: List<OutgoingFile>): List<OutgoingPush> =
    if (files.isEmpty()) {
        listOfNotNull(parseSharedText(body, title))
    } else {
        files.mapIndexed { index, file ->
            if (index == 0) sharedFilePush(file, body, title) else sharedFilePush(file, null, null)
        }
    }
