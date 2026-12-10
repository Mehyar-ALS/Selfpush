package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import java.time.Clock
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mby.selfpush.core.crypto.PairedPeer
import mby.selfpush.core.crypto.Pairing
import mby.selfpush.core.crypto.PairingFailure
import mby.selfpush.core.crypto.PairingIdentity
import mby.selfpush.core.crypto.PairingResult
import mby.selfpush.core.crypto.PublicKeys
import mby.selfpush.core.crypto.ScannedCode
import mby.selfpush.core.crypto.ShownCode
import mby.selfpush.core.crypto.Vouching
import mby.selfpush.core.model.EncryptionPeer
import mby.selfpush.core.model.PeerState
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.CryptoRoster
import mby.selfpush.core.network.PairingMessage
import mby.selfpush.core.network.SelfpushApi

enum class PairingError {
    /** This device's keys are not registered yet, or are lost. */
    NOT_READY,

    /** The server could not be reached or answered with an error. */
    UNAVAILABLE,

    /** Encrypted sharing needs exactly one enabled account on the server. */
    NEEDS_ONE_ACCOUNT,

    /** The server doesn't list the other device as active with keys. */
    PEER_UNAVAILABLE,

    /** This device accepted other keys for that device; keys are never replaced. */
    KEYS_CHANGED,

    /** The server lists other keys for this device than the ones it holds. */
    OWN_KEYS_DIFFER,

    /** No paired device can receive a message right now. */
    NO_RECIPIENTS,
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

/** The code this device shows. Held in memory only. */
class ShowingCode internal constructor(internal val code: ShownCode) {
    val qrText: String get() = code.qrText
}

/** A code this device scanned; its hello is on the way to [peerName]. Held in memory only. */
class ScanningCode internal constructor(internal val scan: ScannedCode, val peerName: String) {
    val peerId: String get() = scan.peer.deviceId
}

/** A checked exchange waiting for the user to compare [words] on both devices. */
class PairingCheck internal constructor(
    val words: List<String>,
    val peerName: String,
    internal val peer: PairedPeer,
) {
    val peerId: String get() = peer.deviceId
}

internal class Trust(val identity: PairingIdentity, val roster: CryptoRoster, val accepted: Map<String, PublicKeys>) {
    fun name(deviceId: String): String = roster.devices.firstOrNull { it.id == deviceId }?.name ?: deviceId
}

/** Runs during sync: accepts vouched devices and publishes this device's own vouches. */
interface DeviceTrust {
    suspend fun refresh()
}

/** Tells the user that a device joined their paired devices through vouching. Implemented by the app. */
fun interface JoinedDeviceNotifier {
    fun joined(name: String, pairedBy: String)
}

/**
 * Pairs this device with the account's other devices and keeps their accepted
 * keys. The server's roster only finds candidates; a device is accepted after
 * a one-scan pairing and the user's word comparison, or when a device already
 * accepted here vouches for it (see docs/adr/0002-vouching-for-paired-devices.md).
 */
@Singleton
class PairingRepository @Inject internal constructor(
    private val store: DataStore<LocalState>,
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
    private val deviceKeys: DeviceKeysRepository,
    private val clock: Clock,
    private val joined: JoinedDeviceNotifier,
) : DeviceTrust {
    private val trustLock = Mutex()

    /** The account's other devices with their pairing state, from a fresh roster. */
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
            EncryptionPeer(device.id, device.name, peerState, pin?.vouchedByName)
        }
        val gone = state.pairedDevices
            .filter { pin -> roster.devices.none { it.id == pin.deviceId } }
            .map { EncryptionPeer(it.deviceId, it.name, PeerState.UNAVAILABLE, it.vouchedByName) }
        return PairingOutcome.Success(listed + gone)
    }

    /** A new code for this device to show. Earlier pairing messages are dropped. */
    suspend fun showCode(): PairingOutcome<ShowingCode> {
        val (identity, _) = identity().valueOr { return it }
        sessions.authenticated { api.takePairingMessages(it) }
        return PairingOutcome.Success(ShowingCode(Pairing.showCode(identity, nowSeconds())))
    }

    /**
     * Checks for a hello from the device that scanned [showing], and answers
     * it. Null while none has arrived. Stale messages are skipped.
     */
    suspend fun checkForHello(showing: ShowingCode): PairingOutcome<PairingCheck?> {
        val messages = mailbox().valueOr { return it }
        if (messages.isEmpty()) return PairingOutcome.Success(null)
        val (_, roster) = identity().valueOr { return it }
        for (message in messages) {
            val result = Pairing.answer(showing.code, message.from, message.body, roster::keysOf, nowSeconds())
            val answered = when (result) {
                is PairingResult.Failure -> if (result.reason in stale) continue else return failed(result.reason)
                is PairingResult.Success -> result.value
            }
            pinConflict(answered.peer.deviceId, answered.peer.keys)?.let { return it }
            when (sessions.authenticated { api.sendPairingMessage(it, message.from, answered.answer) }) {
                is ApiResult.Success -> Unit
                else -> return PairingOutcome.Failed(PairingError.UNAVAILABLE)
            }
            val name = roster.devices.first { it.id == answered.peer.deviceId }.name
            return PairingOutcome.Success(PairingCheck(answered.words, name, answered.peer))
        }
        return PairingOutcome.Success(null)
    }

    /** Reads a code scanned on this device and sends the hello to the device showing it. */
    suspend fun scan(scanned: String): PairingOutcome<ScanningCode> {
        if (!Pairing.looksLikeCode(scanned)) return PairingOutcome.Failed(PairingError.NOT_A_PAIRING_CODE)
        val (identity, roster) = identity().valueOr { return it }
        val scan = when (val result = Pairing.scan(identity, scanned, roster::keysOf, nowSeconds())) {
            is PairingResult.Failure -> return failed(result.reason)
            is PairingResult.Success -> result.value
        }
        pinConflict(scan.peer.deviceId, scan.peer.keys)?.let { return it }
        // Drop older messages, so an answer to an earlier scan can't be mistaken for this one.
        sessions.authenticated { api.takePairingMessages(it) }
        when (sessions.authenticated { api.sendPairingMessage(it, scan.peer.deviceId, scan.hello) }) {
            is ApiResult.Success -> Unit
            else -> return PairingOutcome.Failed(PairingError.UNAVAILABLE)
        }
        val name = roster.devices.first { it.id == scan.peer.deviceId }.name
        return PairingOutcome.Success(ScanningCode(scan, name))
    }

    /** Checks for the answer to [scanning]. Null while none has arrived. */
    suspend fun checkForAnswer(scanning: ScanningCode): PairingOutcome<PairingCheck?> {
        val messages = mailbox().valueOr { return it }
        for (message in messages) {
            if (message.from != scanning.peerId) continue
            return when (val result = Pairing.finish(scanning.scan, message.from, message.body, nowSeconds())) {
                is PairingResult.Failure -> if (result.reason in stale) continue else failed(result.reason)
                is PairingResult.Success ->
                    PairingOutcome.Success(PairingCheck(result.value.words, scanning.peerName, result.value.peer))
            }
        }
        return PairingOutcome.Success(null)
    }

    /**
     * Accepts the peer once the user saw the same words on both devices.
     * Checks a fresh roster first: the peer must still be active with the
     * same keys. Then vouches for it, so the account's other devices accept it.
     */
    suspend fun confirm(check: PairingCheck): PairingOutcome<Unit> {
        val (identity, roster) = identity().valueOr { return it }
        val listed = roster.devices.firstOrNull { it.id == check.peer.deviceId }
            ?: return PairingOutcome.Failed(PairingError.PEER_UNAVAILABLE)
        val keys = listed.publicKeys() ?: return PairingOutcome.Failed(PairingError.PEER_UNAVAILABLE)
        if (keys != check.peer.keys) return PairingOutcome.Failed(PairingError.KEYS_DIFFER)
        val added = pin(identity.deviceId, listed.id, listed.name, keys, voucher = null)
        if (added == Pinned.CONFLICT) return PairingOutcome.Failed(PairingError.KEYS_CHANGED)
        // Failures here only delay vouching; the next sync tries again.
        refresh()
        return PairingOutcome.Success(Unit)
    }

    /** Forgets an accepted device that is gone or whose keys changed. */
    suspend fun forget(deviceId: String) {
        store.updateData { current ->
            current.copy(pairedDevices = current.pairedDevices.filterNot { it.deviceId == deviceId })
        }
    }

    /**
     * Accepts every device that an accepted device vouched for, repeating
     * until nothing changes, and announces each one. Then publishes this
     * device's own vouch for every device it accepted, so devices that
     * accepted this one can accept them too.
     */
    override suspend fun refresh() = trustLock.withLock {
        val (identity, roster) = when (val r = identity()) {
            is PairingOutcome.Failed -> return@withLock
            is PairingOutcome.Success -> r.value
        }
        forgetGoneSmsPhones(roster)
        val pins = store.data.first().pairedDevices.associateBy { it.deviceId }
        // Only accepted devices that are still active with the same keys can vouch.
        val accepted = roster.devices
            .filter { device -> pins[device.id]?.let { it.publicKeys() == device.publicKeys() } == true }
            .associateTo(linkedMapOf<String, PublicKeys>()) { it.id to it.publicKeys()!! }
        var changed = true
        while (changed) {
            changed = false
            for (device in roster.devices) {
                if (device.id == identity.deviceId || device.id in accepted || device.id in pins) continue
                val keys = device.publicKeys() ?: continue
                val voucher = device.vouches.firstOrNull { vouch ->
                    val voucherKeys = accepted[vouch.by] ?: return@firstOrNull false
                    val signature = vouch.signature.decodeBase64Url() ?: return@firstOrNull false
                    Vouching.verify(
                        identity.serverInstanceId, identity.username, vouch.by, voucherKeys,
                        PairedPeer(device.id, keys), signature,
                    )
                } ?: continue
                val voucherName = roster.devices.first { it.id == voucher.by }.name
                if (pin(identity.deviceId, device.id, device.name, keys, voucher.by to voucherName) == Pinned.ADDED) {
                    joined.joined(device.name, voucherName)
                }
                accepted[device.id] = keys
                changed = true
            }
        }
        for ((id, keys) in accepted) {
            val device = roster.devices.first { it.id == id }
            if (device.vouches.any { it.by == identity.deviceId }) continue
            val signature = Vouching.vouch(identity, PairedPeer(id, keys))
            sessions.authenticated { api.putVouch(it, id, encoder.encodeToString(signature)) }
        }
    }

    /**
     * This device's identity, a fresh roster, and the devices it accepted that
     * the roster still lists as active with the same keys.
     */
    internal suspend fun trust(): PairingOutcome<Trust> {
        val (identity, roster) = identity().valueOr { return it }
        val pins = store.data.first().pairedDevices.associateBy { it.deviceId }
        val accepted = roster.devices
            .filter { it.id != identity.deviceId && it.publicKeys() != null && pins[it.id]?.publicKeys() == it.publicKeys() }
            .associate { it.id to it.publicKeys()!! }
        return PairingOutcome.Success(Trust(identity, roster, accepted))
    }

    /**
     * A phone removed from the account can no longer share its SMS: drop it
     * from the SMS tab. Its pin stays, so the pairing list still shows it as
     * unavailable until it is forgotten there.
     */
    private suspend fun forgetGoneSmsPhones(roster: CryptoRoster) {
        val listed = roster.devices.mapTo(HashSet()) { it.id }
        store.updateData { state ->
            val gone = state.sms.sharing.keys - listed
            if (gone.isEmpty()) state else state.copy(sms = state.sms.copy(sharing = state.sms.sharing - gone))
        }
    }

    private enum class Pinned { ADDED, ALREADY, CONFLICT }

    /** Accepts [keys] for [deviceId]; a device ID accepted with other keys is never replaced. */
    private suspend fun pin(
        myId: String,
        deviceId: String,
        name: String,
        keys: PublicKeys,
        voucher: Pair<String, String>?,
    ): Pinned? {
        var outcome: Pinned? = null
        store.updateData { current ->
            if (current.session?.deviceId != myId) return@updateData current
            val existing = current.pairedDevices.firstOrNull { it.deviceId == deviceId }
            when {
                existing == null -> {
                    outcome = Pinned.ADDED
                    current.copy(
                        pairedDevices = current.pairedDevices + StoredPeer(
                            deviceId = deviceId,
                            name = name,
                            encryptionPublicKey = keys.encodedEncryption,
                            signingPublicKey = keys.encodedSigning,
                            pairedAtMillis = clock.millis(),
                            vouchedBy = voucher?.first,
                            vouchedByName = voucher?.second,
                        ),
                    )
                }
                existing.publicKeys() == keys -> {
                    outcome = Pinned.ALREADY
                    current
                }
                else -> {
                    outcome = Pinned.CONFLICT
                    current
                }
            }
        }
        return outcome
    }

    private suspend fun mailbox(): PairingOutcome<List<PairingMessage>> =
        when (val result = sessions.authenticated { api.takePairingMessages(it) }) {
            is ApiResult.Success -> PairingOutcome.Success(result.value)
            else -> PairingOutcome.Failed(PairingError.UNAVAILABLE)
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

    /** A device ID accepted here with other keys can never be paired again. */
    private suspend fun pinConflict(peerId: String, keys: PublicKeys): PairingOutcome.Failed? {
        val pin = store.data.first().pairedDevices.firstOrNull { it.deviceId == peerId } ?: return null
        return if (pin.publicKeys() == keys) null else PairingOutcome.Failed(PairingError.KEYS_CHANGED)
    }

    private fun failed(reason: PairingFailure) = PairingOutcome.Failed(reason.toError())

    private fun nowSeconds() = clock.millis() / 1000

    private companion object {
        /** Failures of a leftover message meant for an earlier code or scan: skipped, not shown. */
        val stale = setOf(
            PairingFailure.WRONG_OFFER,
            PairingFailure.WRONG_STEP,
            PairingFailure.NOT_A_PAIRING_CODE,
            PairingFailure.NOT_FOR_THIS_DEVICE,
            PairingFailure.ALREADY_USED,
        )
        val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    }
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

private fun CryptoRoster.keysOf(deviceId: String): PublicKeys? = devices.firstOrNull { it.id == deviceId }?.publicKeys()

private fun String.decodeBase64Url(): ByteArray? = try {
    Base64.getUrlDecoder().decode(this)
} catch (_: IllegalArgumentException) {
    null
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
