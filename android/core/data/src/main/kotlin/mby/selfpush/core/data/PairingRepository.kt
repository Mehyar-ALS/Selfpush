package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import mby.selfpush.core.crypto.Pairing
import mby.selfpush.core.crypto.PairedPeer
import mby.selfpush.core.crypto.PairingFailure
import mby.selfpush.core.crypto.PairingIdentity
import mby.selfpush.core.crypto.PairingResult
import mby.selfpush.core.crypto.PendingOffer
import mby.selfpush.core.crypto.PublicKeys
import mby.selfpush.core.model.EncryptionPeer
import mby.selfpush.core.model.PeerState
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.CryptoRoster
import mby.selfpush.core.network.SelfpushApi

enum class PairingError {
    /** This phone's keys are not registered yet, or are lost. */
    NOT_READY,

    /** The server could not be reached or answered with an error. */
    UNAVAILABLE,

    /** Encrypted sharing needs exactly one enabled account on the server. */
    NEEDS_ONE_ACCOUNT,

    /** The server doesn't list the other phone as active with keys. */
    PEER_UNAVAILABLE,

    /** This phone pinned other keys for that device; keys are never replaced. */
    KEYS_CHANGED,

    /** The server lists other keys for this phone than the ones it holds. */
    OWN_KEYS_DIFFER,
    NOT_A_PAIRING_CODE,
    WRONG_STEP,
    WRONG_SERVER,
    WRONG_ACCOUNT,
    NOT_FOR_THIS_DEVICE,
    WRONG_OFFER,
    EXPIRED,
    KEYS_DIFFER,
    INVALID,
    ALREADY_USED,
}

sealed interface PairingOutcome<out T> {
    data class Success<T>(val value: T) : PairingOutcome<T>

    data class Failed(val error: PairingError) : PairingOutcome<Nothing>
}

/** The offer this phone shows. Held in memory only. */
class OutgoingPairing internal constructor(internal val offer: PendingOffer, val peerName: String) {
    val qrText: String get() = offer.qrText
    val peerId: String get() = offer.peerDeviceId
}

/**
 * A checked exchange waiting for the user to compare [words] on both phones.
 * [replyQrText] is set on the phone that scanned the offer: it shows the reply.
 */
class PairingCheck internal constructor(
    val words: List<String>,
    val peerName: String,
    val replyQrText: String?,
    internal val peer: PairedPeer,
) {
    val peerId: String get() = peer.deviceId
}

/**
 * Pairs this phone with the account's other phones and keeps their pinned
 * keys. The server's roster only finds candidates; pinning needs the QR
 * exchange and the user's word comparison (see tasks/t7-e2ee.md).
 */
@Singleton
class PairingRepository @Inject internal constructor(
    private val store: DataStore<LocalState>,
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
    private val deviceKeys: DeviceKeysRepository,
    private val clock: Clock,
) {
    /** The account's other phones with their pairing state, from a fresh roster. */
    suspend fun peers(): PairingOutcome<List<EncryptionPeer>> {
        val roster = when (val r = roster()) {
            is PairingOutcome.Failed -> return r
            is PairingOutcome.Success -> r.value
        }
        val state = store.data.first()
        val me = state.session?.deviceId ?: return PairingOutcome.Failed(PairingError.UNAVAILABLE)
        val pins = state.pairedDevices.associateBy { it.deviceId }
        val listed = roster.devices.filter { it.id != me }.map { device ->
            val keys = device.publicKeys()
            val pin = pins[device.id]
            val peerState = when {
                pin != null && keys != pin.publicKeys() -> PeerState.KEYS_CHANGED
                pin != null -> PeerState.PAIRED
                keys == null -> PeerState.NOT_READY
                else -> PeerState.UNPAIRED
            }
            EncryptionPeer(device.id, device.name, peerState)
        }
        val gone = state.pairedDevices
            .filter { pin -> roster.devices.none { it.id == pin.deviceId } }
            .map { EncryptionPeer(it.deviceId, it.name, PeerState.UNAVAILABLE) }
        return PairingOutcome.Success(listed + gone)
    }

    /** Starts pairing from this phone with [peerId]. */
    suspend fun startOffer(peerId: String): PairingOutcome<OutgoingPairing> {
        val (identity, roster) = identity().valueOr { return it }
        val device = roster.devices.firstOrNull { it.id == peerId && it.id != identity.deviceId }
        val keys = device?.publicKeys() ?: return PairingOutcome.Failed(PairingError.PEER_UNAVAILABLE)
        pinConflict(peerId, keys)?.let { return it }
        val offer = Pairing.offer(identity, peerId, keys, nowSeconds())
        return PairingOutcome.Success(OutgoingPairing(offer, device.name))
    }

    /** Answers an offer scanned on this phone. */
    suspend fun answer(scanned: String): PairingOutcome<PairingCheck> {
        if (!Pairing.isOffer(scanned)) return PairingOutcome.Failed(checkFormat(scanned))
        val (identity, roster) = identity().valueOr { return it }
        val result = Pairing.answer(identity, scanned, { id -> roster.devices.firstOrNull { it.id == id }?.publicKeys() }, nowSeconds())
        val answer = when (result) {
            is PairingResult.Failure -> return PairingOutcome.Failed(result.reason.toError())
            is PairingResult.Success -> result.value
        }
        pinConflict(answer.peer.deviceId, answer.peer.keys)?.let { return it }
        val name = roster.devices.first { it.id == answer.peer.deviceId }.name
        return PairingOutcome.Success(PairingCheck(answer.words, name, answer.qrText, answer.peer))
    }

    /** Checks the reply scanned on the phone that showed [offer]. */
    fun finish(offer: OutgoingPairing, scanned: String): PairingOutcome<PairingCheck> =
        when (val result = Pairing.finish(offer.offer, scanned, nowSeconds())) {
            is PairingResult.Failure -> PairingOutcome.Failed(result.reason.toError())
            is PairingResult.Success ->
                PairingOutcome.Success(PairingCheck(result.value.words, offer.peerName, null, result.value.peer))
        }

    /**
     * Pins the peer once the user saw the same words on both phones. Checks a
     * fresh roster first: the peer must still be active with the same keys.
     */
    suspend fun confirm(check: PairingCheck): PairingOutcome<Unit> {
        val (identity, roster) = identity().valueOr { return it }
        val listed = roster.devices.firstOrNull { it.id == check.peer.deviceId }
            ?: return PairingOutcome.Failed(PairingError.PEER_UNAVAILABLE)
        val keys = listed.publicKeys() ?: return PairingOutcome.Failed(PairingError.PEER_UNAVAILABLE)
        if (keys != check.peer.keys) return PairingOutcome.Failed(PairingError.KEYS_DIFFER)
        var conflict = false
        store.updateData { current ->
            if (current.session?.deviceId != identity.deviceId) return@updateData current
            val existing = current.pairedDevices.firstOrNull { it.deviceId == listed.id }
            when {
                existing == null -> current.copy(
                    pairedDevices = current.pairedDevices + StoredPeer(
                        deviceId = listed.id,
                        name = listed.name,
                        encryptionPublicKey = keys.encodedEncryption,
                        signingPublicKey = keys.encodedSigning,
                        pairedAtMillis = clock.millis(),
                    ),
                )
                existing.publicKeys() == keys -> current
                else -> {
                    conflict = true
                    current
                }
            }
        }
        return if (conflict) PairingOutcome.Failed(PairingError.KEYS_CHANGED) else PairingOutcome.Success(Unit)
    }

    /** Forgets a pinned phone. It can be paired again only while its keys are unchanged. */
    suspend fun forget(deviceId: String) {
        store.updateData { current ->
            current.copy(pairedDevices = current.pairedDevices.filterNot { it.deviceId == deviceId })
        }
    }

    private suspend fun identity(): PairingOutcome<Pair<PairingIdentity, CryptoRoster>> {
        val signedIn = sessions.state.first() as? SessionState.SignedIn
            ?: return PairingOutcome.Failed(PairingError.UNAVAILABLE)
        val keys = deviceKeys.registeredKeys() ?: return PairingOutcome.Failed(PairingError.NOT_READY)
        val roster = roster().valueOr { return it }
        val session = signedIn.session
        val listedSelf = roster.devices.firstOrNull { it.id == session.deviceId }?.publicKeys()
        if (listedSelf != keys.publicKeys) return PairingOutcome.Failed(PairingError.OWN_KEYS_DIFFER)
        val identity = PairingIdentity(roster.serverInstanceId, session.username, session.deviceId, keys)
        return PairingOutcome.Success(identity to roster)
    }

    private suspend fun roster(): PairingOutcome<CryptoRoster> =
        when (val result = sessions.authenticated { api.cryptoRoster(it) }) {
            null -> PairingOutcome.Failed(PairingError.UNAVAILABLE)
            is ApiResult.Success -> PairingOutcome.Success(result.value)
            is ApiResult.HttpError -> PairingOutcome.Failed(
                if (result.code == "CRYPTO_SINGLE_ACCOUNT_REQUIRED") PairingError.NEEDS_ONE_ACCOUNT else PairingError.UNAVAILABLE,
            )
            else -> PairingOutcome.Failed(PairingError.UNAVAILABLE)
        }

    /** A device ID pinned here with other keys can never be paired again. */
    private suspend fun pinConflict(peerId: String, keys: PublicKeys): PairingOutcome.Failed? {
        val pin = store.data.first().pairedDevices.firstOrNull { it.deviceId == peerId } ?: return null
        return if (pin.publicKeys() == keys) null else PairingOutcome.Failed(PairingError.KEYS_CHANGED)
    }

    private fun checkFormat(scanned: String): PairingError =
        if (scanned.startsWith("SELFPUSH-PAIR:")) PairingError.WRONG_STEP else PairingError.NOT_A_PAIRING_CODE

    private fun nowSeconds() = clock.millis() / 1000
}

private inline fun <T> PairingOutcome<T>.valueOr(fail: (PairingOutcome.Failed) -> Nothing): T = when (this) {
    is PairingOutcome.Success -> value
    is PairingOutcome.Failed -> fail(this)
}

private fun mby.selfpush.core.network.RosterDevice.publicKeys(): PublicKeys? {
    val encryption = encryptionPublicKey ?: return null
    val signing = signingPublicKey ?: return null
    return PublicKeys.decode(encryption, signing)
}

private fun StoredPeer.publicKeys(): PublicKeys? = PublicKeys.decode(encryptionPublicKey, signingPublicKey)

private fun PairingFailure.toError() = when (this) {
    PairingFailure.NOT_A_PAIRING_CODE -> PairingError.NOT_A_PAIRING_CODE
    PairingFailure.WRONG_STEP -> PairingError.WRONG_STEP
    PairingFailure.WRONG_SERVER -> PairingError.WRONG_SERVER
    PairingFailure.WRONG_ACCOUNT -> PairingError.WRONG_ACCOUNT
    PairingFailure.NOT_FOR_THIS_DEVICE -> PairingError.NOT_FOR_THIS_DEVICE
    PairingFailure.WRONG_OFFER -> PairingError.WRONG_OFFER
    PairingFailure.EXPIRED -> PairingError.EXPIRED
    PairingFailure.UNKNOWN_DEVICE -> PairingError.PEER_UNAVAILABLE
    PairingFailure.KEYS_DIFFER -> PairingError.KEYS_DIFFER
    PairingFailure.INVALID -> PairingError.INVALID
    PairingFailure.ALREADY_USED -> PairingError.ALREADY_USED
}
