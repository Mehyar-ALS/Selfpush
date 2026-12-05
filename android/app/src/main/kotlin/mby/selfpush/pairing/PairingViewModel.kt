package mby.selfpush.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import mby.selfpush.core.data.EncryptedInbox
import mby.selfpush.core.data.EncryptedMessages
import mby.selfpush.core.data.PairingCheck
import mby.selfpush.core.data.PairingError
import mby.selfpush.core.data.PairingOutcome
import mby.selfpush.core.data.PairingRepository
import mby.selfpush.core.data.ShareTargetColors
import mby.selfpush.core.data.ShowingCode
import mby.selfpush.core.model.EncryptionPeer

sealed interface PairingStep {
    data object Overview : PairingStep

    /** This device shows its code and waits for the scanning device's hello. */
    data class ShowCode(val code: ShowingCode) : PairingStep

    /** The camera is open. */
    data object Scan : PairingStep

    /** This device scanned a code and waits for [peerName]'s answer. */
    data class Waiting(val peerName: String) : PairingStep

    /** Both sides checked out: the user compares the words. */
    data class Compare(val check: PairingCheck) : PairingStep

    data class Paired(val name: String) : PairingStep

    /** [retryScan] when scanning again can help; otherwise pairing starts over. */
    data class Failed(val error: PairingError, val retryScan: Boolean) : PairingStep

    /** The user said the words differ; nothing was saved. */
    data object Mismatch : PairingStep
}

/** The result of the last test message: who it went to, or why it wasn't sent. */
sealed interface TestSend {
    data class Sent(val to: List<String>) : TestSend

    data class Failed(val error: PairingError) : TestSend
}

data class PairingUiState(
    val step: PairingStep = PairingStep.Overview,
    val peers: List<EncryptionPeer>? = null,
    val peersError: PairingError? = null,
    val busy: Boolean = false,
    val testSend: TestSend? = null,
)

@HiltViewModel
class PairingViewModel @Inject constructor(
    private val pairing: PairingRepository,
    private val messages: EncryptedMessages,
    shareTargetColors: ShareTargetColors,
) : ViewModel() {
    private val state = MutableStateFlow(PairingUiState())
    val ui: StateFlow<PairingUiState> = state.asStateFlow()

    val inbox: StateFlow<EncryptedInbox> =
        messages.inbox.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), EncryptedInbox(emptyList(), 0))

    val shareColors = shareTargetColors.colors.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private var work: Job? = null

    /** Checks the server's mailbox while a code is shown or an answer is awaited. */
    private var polling: Job? = null

    init {
        loadPeers()
    }

    fun loadPeers() = launch { refreshPeers() }

    fun showCode() = launch {
        when (val result = pairing.showCode()) {
            is PairingOutcome.Success -> {
                val code = result.value
                step(PairingStep.ShowCode(code))
                poll { pairing.checkForHello(code) }
            }
            is PairingOutcome.Failed -> step(PairingStep.Failed(result.error, retryScan = false))
        }
    }

    fun scan() {
        stopPolling()
        step(PairingStep.Scan)
    }

    fun onScanned(text: String) {
        if (state.value.step != PairingStep.Scan) return
        launch {
            when (val result = pairing.scan(text)) {
                is PairingOutcome.Success -> {
                    val scanning = result.value
                    step(PairingStep.Waiting(scanning.peerName))
                    poll { pairing.checkForAnswer(scanning) }
                }
                is PairingOutcome.Failed -> step(PairingStep.Failed(result.error, retryScan = result.error in RETRYABLE))
            }
        }
    }

    /** The user saw the same words on both devices. */
    fun confirm() {
        val check = (state.value.step as? PairingStep.Compare)?.check ?: return
        launch {
            when (val result = pairing.confirm(check)) {
                is PairingOutcome.Success -> step(PairingStep.Paired(check.peerName))
                is PairingOutcome.Failed -> step(PairingStep.Failed(result.error, retryScan = false))
            }
            refreshPeers()
        }
    }

    fun wordsDiffer() = step(PairingStep.Mismatch)

    /** Encrypts [text] to every paired device. */
    fun sendTest(text: String) {
        if (text.isBlank()) return
        launch {
            val result = when (val r = messages.sendTest(text.trim())) {
                is PairingOutcome.Success -> TestSend.Sent(r.value)
                is PairingOutcome.Failed -> TestSend.Failed(r.error)
            }
            state.update { it.copy(testSend = result) }
            refreshPeers()
        }
    }

    fun clearMessages() {
        viewModelScope.launch { messages.clear() }
    }

    fun forget(peerId: String) = launch {
        pairing.forget(peerId)
        refreshPeers()
    }

    /** Leaves the current exchange; a shown code or a scan can no longer be finished. */
    fun backToOverview() {
        work?.cancel()
        stopPolling()
        state.update { it.copy(step = PairingStep.Overview, busy = false) }
    }

    /**
     * Asks [check] every few seconds until it returns the words to compare or
     * fails. Gives up once the code would have expired.
     */
    private fun poll(check: suspend () -> PairingOutcome<PairingCheck?>) {
        stopPolling()
        polling = viewModelScope.launch {
            val outcome: PairingOutcome<PairingCheck>? = withTimeoutOrNull(CODE_LIFETIME) {
                var found: PairingOutcome<PairingCheck>? = null
                while (found == null) {
                    delay(POLL_INTERVAL)
                    // A server that can't be reached now may answer on the next try.
                    found = when (val result = check()) {
                        is PairingOutcome.Failed -> result.takeIf { it.error != PairingError.UNAVAILABLE }
                        is PairingOutcome.Success -> result.value?.let { PairingOutcome.Success(it) }
                    }
                }
                found
            }
            when (outcome) {
                null -> step(PairingStep.Failed(PairingError.EXPIRED, retryScan = false))
                is PairingOutcome.Success -> step(PairingStep.Compare(outcome.value))
                is PairingOutcome.Failed -> step(PairingStep.Failed(outcome.error, retryScan = false))
            }
        }
    }

    private fun stopPolling() {
        polling?.cancel()
        polling = null
    }

    private suspend fun refreshPeers() {
        state.update { it.copy(peers = null, peersError = null) }
        when (val result = pairing.peers()) {
            is PairingOutcome.Success -> state.update { it.copy(peers = result.value) }
            is PairingOutcome.Failed -> state.update { it.copy(peersError = result.error) }
        }
    }

    private fun step(step: PairingStep) = state.update { it.copy(step = step) }

    private fun launch(block: suspend () -> Unit) {
        if (state.value.busy) return
        work = viewModelScope.launch {
            state.update { it.copy(busy = true) }
            try {
                block()
            } finally {
                state.update { it.copy(busy = false) }
            }
        }
    }

    private companion object {
        val POLL_INTERVAL = 2.seconds

        /** Matches the code lifetime in the pairing protocol. */
        val CODE_LIFETIME = 5.minutes

        /** Errors that mean the wrong code was scanned; the right one may still work. */
        val RETRYABLE = setOf(
            PairingError.NOT_A_PAIRING_CODE,
            PairingError.WRONG_SERVER,
            PairingError.WRONG_ACCOUNT,
            PairingError.NOT_FOR_THIS_DEVICE,
            PairingError.EXPIRED,
        )
    }
}
