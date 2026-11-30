package mby.selfpush.share

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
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
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.model.parseSharedText
import mby.selfpush.core.model.tooLong

data class ShareUiState(
    /** False until the sign-in has been read. */
    val loaded: Boolean = false,
    val signedIn: Boolean = false,
    val accountDisabled: Boolean = false,
    /** What will be sent, or null when the share held nothing to send. */
    val push: OutgoingPush? = null,
    /** The other devices, or null while they load or when they could not be loaded. */
    val devices: List<AccountDevice>? = null,
    val devicesFailed: Boolean = false,
    val target: SendTarget = SendTarget.AllDevices,
    val sending: Boolean = false,
    /** The push is queued; the screen closes. */
    val queued: Boolean = false,
) {
    val canSend: Boolean
        get() = signedIn && !accountDisabled && push != null && !push.tooLong && !sending && !queued
}

@HiltViewModel
class ShareViewModel @Inject constructor(
    private val sessions: SessionRepository,
    private val outbox: OutboxRepository,
) : ViewModel() {
    private val state = MutableStateFlow(ShareUiState())
    val ui: StateFlow<ShareUiState> = state.asStateFlow()
    private var opened = false

    /** Reads what was shared. Later calls, after the screen is recreated, are ignored. */
    fun open(text: String?, subject: String?) {
        if (opened) return
        opened = true
        val push = parseSharedText(text, subject)
        viewModelScope.launch {
            val session = sessions.state.first() as? SessionState.SignedIn
            state.update {
                it.copy(loaded = true, signedIn = session != null, accountDisabled = session?.accountDisabled == true, push = push)
            }
            if (state.value.canSend) loadDevices()
        }
    }

    fun choose(target: SendTarget) = state.update { it.copy(target = target) }

    fun send() {
        val current = state.value
        val push = current.push ?: return
        if (!current.canSend) return
        state.update { it.copy(sending = true) }
        viewModelScope.launch {
            val queued = outbox.send(push, current.target)
            state.update { it.copy(sending = false, queued = queued, signedIn = queued) }
        }
    }

    private suspend fun loadDevices() {
        val devices = outbox.otherDevices()?.sortedBy { it.name.lowercase() }
        state.update { it.copy(devices = devices, devicesFailed = devices == null) }
    }
}
