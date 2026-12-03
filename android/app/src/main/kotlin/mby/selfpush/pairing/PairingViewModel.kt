package mby.selfpush.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mby.selfpush.core.data.OutgoingPairing
import mby.selfpush.core.data.PairingCheck
import mby.selfpush.core.data.PairingError
import mby.selfpush.core.data.PairingOutcome
import mby.selfpush.core.data.PairingRepository
import mby.selfpush.core.model.EncryptionPeer

sealed interface PairingStep {
    data object Overview : PairingStep

    /** This phone shows its offer and waits for the other phone's reply. */
    data class ShowOffer(val pairing: OutgoingPairing) : PairingStep

    /** The camera is open; [forReply] when it reads the reply to this phone's offer. */
    data class Scan(val forReply: Boolean) : PairingStep

    /** This phone scanned an offer: it shows its reply and the words. */
    data class ShowReply(val check: PairingCheck) : PairingStep

    /** This phone read the reply: the user compares the words. */
    data class Compare(val check: PairingCheck) : PairingStep

    data class Paired(val name: String) : PairingStep

    /** [retryScan] when scanning again can help; otherwise pairing starts over. */
    data class Failed(val error: PairingError, val retryScan: Boolean) : PairingStep

    /** The user said the words differ; nothing was saved. */
    data object Mismatch : PairingStep
}

data class PairingUiState(
    val step: PairingStep = PairingStep.Overview,
    val peers: List<EncryptionPeer>? = null,
    val peersError: PairingError? = null,
    val busy: Boolean = false,
)

@HiltViewModel
class PairingViewModel @Inject constructor(private val pairing: PairingRepository) : ViewModel() {
    private val state = MutableStateFlow(PairingUiState())
    val ui: StateFlow<PairingUiState> = state.asStateFlow()

    /** The offer this phone shows, kept until a reply is checked or pairing is left. */
    private var offer: OutgoingPairing? = null
    private var work: Job? = null

    init {
        loadPeers()
    }

    fun loadPeers() = launch { refreshPeers() }

    fun offerTo(peerId: String) = launch {
        when (val result = pairing.startOffer(peerId)) {
            is PairingOutcome.Success -> {
                offer = result.value
                step(PairingStep.ShowOffer(result.value))
            }
            is PairingOutcome.Failed -> step(PairingStep.Failed(result.error, retryScan = false))
        }
    }

    fun scanOffer() {
        offer = null
        step(PairingStep.Scan(forReply = false))
    }

    fun scanReply() {
        if (offer != null) step(PairingStep.Scan(forReply = true))
    }

    /** Back to the camera after a scan failed. */
    fun scanAgain() {
        step(PairingStep.Scan(forReply = offer != null))
    }

    fun onScanned(text: String) {
        val current = state.value.step as? PairingStep.Scan ?: return
        launch {
            val outgoing = offer
            if (current.forReply && outgoing != null) {
                when (val result = pairing.finish(outgoing, text)) {
                    is PairingOutcome.Success -> {
                        offer = null
                        step(PairingStep.Compare(result.value))
                    }
                    // A wrong code can be scanned again; a checked reply used up the offer.
                    is PairingOutcome.Failed -> {
                        val retry = result.error in RETRYABLE
                        if (!retry) offer = null
                        step(PairingStep.Failed(result.error, retryScan = retry))
                    }
                }
            } else {
                when (val result = pairing.answer(text)) {
                    is PairingOutcome.Success -> step(PairingStep.ShowReply(result.value))
                    is PairingOutcome.Failed -> step(PairingStep.Failed(result.error, retryScan = result.error in RETRYABLE))
                }
            }
        }
    }

    /** The user saw the same words on both phones. */
    fun confirm() {
        val check = when (val step = state.value.step) {
            is PairingStep.ShowReply -> step.check
            is PairingStep.Compare -> step.check
            else -> return
        }
        launch {
            when (val result = pairing.confirm(check)) {
                is PairingOutcome.Success -> step(PairingStep.Paired(check.peerName))
                is PairingOutcome.Failed -> step(PairingStep.Failed(result.error, retryScan = false))
            }
            refreshPeers()
        }
    }

    fun wordsDiffer() {
        offer = null
        step(PairingStep.Mismatch)
    }

    fun forget(peerId: String) = launch {
        pairing.forget(peerId)
        refreshPeers()
    }

    /** Leaves the current exchange; an offer on screen can no longer be finished. */
    fun backToOverview() {
        work?.cancel()
        offer = null
        state.update { it.copy(step = PairingStep.Overview, busy = false) }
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
        /** Errors that mean the wrong code was scanned; the right one may still work. */
        val RETRYABLE = setOf(
            PairingError.NOT_A_PAIRING_CODE,
            PairingError.WRONG_STEP,
            PairingError.WRONG_OFFER,
            PairingError.NOT_FOR_THIS_DEVICE,
        )
    }
}
