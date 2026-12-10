package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import java.time.Clock
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mby.selfpush.core.crypto.EnvelopeFailure
import mby.selfpush.core.crypto.EnvelopeResult
import mby.selfpush.core.crypto.Envelopes
import mby.selfpush.core.crypto.PairedPeer
import mby.selfpush.core.crypto.Payload
import mby.selfpush.core.network.ApiResult

/** A decrypted test message from another paired device. */
data class ReceivedMessage(val senderName: String, val text: String, val receivedAtMillis: Long)

/** What this device received end-to-end encrypted, and how many envelopes it threw away. */
data class EncryptedInbox(val messages: List<ReceivedMessage>, val rejected: Int)

/** Shows a decrypted test message. Implemented by the app. */
fun interface EncryptedMessageNotifier {
    fun testMessage(from: String, text: String)
}

/** Runs during sync: fetches, checks and stores the envelopes waiting for this device. */
interface EnvelopeReceiver {
    suspend fun receive()
}

/**
 * Sends and receives end-to-end encrypted envelopes between paired devices
 * (see docs/adr/0001-e2ee-for-every-account.md). For now it carries test messages,
 * which prove the path before notifications and SMS use it.
 */
@Singleton
class EncryptedMessages @Inject internal constructor(
    private val store: DataStore<LocalState>,
    private val sessions: SessionRepository,
    private val api: mby.selfpush.core.network.SelfpushApi,
    private val pairing: PairingRepository,
    private val clock: Clock,
    private val notifier: EncryptedMessageNotifier,
    private val sender: EnvelopeSender,
    private val mirror: MirrorRepository,
    private val sms: SmsRepository,
) : EnvelopeReceiver {
    private val receiveLock = Mutex()

    val inbox: Flow<EncryptedInbox> = store.data.map { state ->
        EncryptedInbox(
            state.receivedMessages.map { ReceivedMessage(it.senderName, it.text, it.receivedAtMillis) },
            state.rejectedEnvelopes,
        )
    }

    /**
     * Encrypts [text] to every paired device the server lists as active with
     * the same keys, and stores all envelopes or none. Returns the names of
     * the devices it was sent to.
     */
    suspend fun sendTest(text: String): PairingOutcome<List<String>> {
        val trust = when (val r = pairing.trust()) {
            is PairingOutcome.Failed -> return r
            is PairingOutcome.Success -> r.value
        }
        return when (val sent = sender.send(trust, TEST_TYPE, text.encodeToByteArray(), TEST_LIFETIME_SECONDS)) {
            is PairingOutcome.Failed -> sent
            is PairingOutcome.Success -> PairingOutcome.Success(trust.accepted.keys.map(trust::name))
        }
    }

    /** Forgets the received test messages and the count of discarded envelopes. */
    suspend fun clear() {
        store.updateData { it.copy(receivedMessages = emptyList(), rejectedEnvelopes = 0) }
    }

    /**
     * Opens each waiting envelope. A good one is stored with its
     * deduplication record in one write before it is acknowledged; a repeat is
     * acknowledged without showing it again. One from a device not accepted
     * yet stays on the server until vouching accepts it or it expires.
     * Anything else is counted, discarded and acknowledged.
     */
    override suspend fun receive() = receiveLock.withLock {
        val trust = (pairing.trust() as? PairingOutcome.Success)?.value ?: return@withLock
        val waiting = (sessions.authenticated { api.waitingEnvelopes(it) } as? ApiResult.Success)?.value ?: return@withLock
        for (envelope in waiting) {
            val now = clock.millis() / 1000
            val result = Envelopes.open(trust.identity, envelope.from, envelope.messageId, envelope.body, trust.accepted::get, now)
            when (result) {
                is EnvelopeResult.Failed -> {
                    if (result.reason == EnvelopeFailure.UNKNOWN_SENDER) continue
                    store.updateData { it.copy(rejectedEnvelopes = it.rejectedEnvelopes + 1) }
                }
                is EnvelopeResult.Opened -> {
                    val opened = result.envelope
                    val id = encoder.encodeToString(opened.messageId)
                    val text = opened.payload.body.decodeToString()
                    val show = opened.payload.type == TEST_TYPE
                    var fresh = false
                    store.updateData { current ->
                        if (current.session?.deviceId != trust.identity.deviceId) return@updateData current
                        val seen = current.seenEnvelopes.filter { it.keepUntilSeconds >= now }
                        if (seen.any { it.senderId == opened.senderId && it.messageId == id }) {
                            return@updateData current.copy(seenEnvelopes = seen)
                        }
                        fresh = true
                        val record = SeenEnvelope(opened.senderId, id, opened.expiresAt + Envelopes.CLOCK_SKEW_SECONDS)
                        val message = StoredMessage(opened.senderId, trust.name(opened.senderId), text, clock.millis())
                        current.copy(
                            seenEnvelopes = seen + record,
                            receivedMessages = if (show) (listOf(message) + current.receivedMessages).take(MAX_MESSAGES) else current.receivedMessages,
                        )
                    }
                    if (fresh && show) notifier.testMessage(trust.name(opened.senderId), text)
                    if (fresh) {
                        val from = opened.senderId
                        when (opened.payload.type) {
                            MIRROR_TYPE -> mirror.received(from, trust.name(from), opened.payload.body)
                            ACTION_TYPE -> mirror.command(from, opened.payload.body)
                            RESULT_TYPE -> mirror.result(from, trust.name(from), opened.payload.body)
                            SMS_TYPE -> sms.received(from, trust.name(from), opened.payload.body)
                            SMS_SEND_TYPE -> sms.command(from, opened.payload.body)
                            SMS_STATUS_TYPE -> sms.status(from, trust.name(from), opened.payload.body)
                            SMS_SHARE_TYPE -> sms.notice(from, opened.payload.body)
                            SMS_QUERY_TYPE -> sms.query(from, opened.payload.body)
                            SMS_ANSWER_TYPE -> sms.answer(from, opened.payload.body)
                        }
                    }
                }
            }
            sessions.authenticated { api.ackEnvelope(it, envelope.id) }
        }
    }

    internal companion object {
        const val TEST_TYPE = "test"
        const val TEST_LIFETIME_SECONDS = 24L * 60 * 60
        const val MAX_MESSAGES = 20
        val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    }
}

/** Seals one payload to every accepted device and stores all envelopes or none. */
internal class EnvelopeSender @Inject constructor(
    private val sessions: SessionRepository,
    private val api: mby.selfpush.core.network.SelfpushApi,
    private val clock: Clock,
) {
    suspend fun send(trust: Trust, type: String, body: ByteArray, lifetimeSeconds: Long): PairingOutcome<Unit> {
        if (trust.accepted.isEmpty()) return PairingOutcome.Failed(PairingError.NO_RECIPIENTS)
        val now = clock.millis() / 1000
        val messageId = Envelopes.newMessageId()
        val expiresAt = now + lifetimeSeconds
        val payload = Payload(type, body)
        val envelopes = trust.accepted.map { (id, keys) ->
            id to Envelopes.seal(trust.identity, PairedPeer(id, keys), messageId, now, expiresAt, payload)
        }
        // A retry repeats the exact same bytes, so the server stores the send once.
        var result = sessions.authenticated { api.sendEnvelopes(it, messageId, expiresAt, envelopes) }
        if (result is ApiResult.NetworkError) result = sessions.authenticated { api.sendEnvelopes(it, messageId, expiresAt, envelopes) }
        return when {
            result is ApiResult.Success -> PairingOutcome.Success(Unit)
            result is ApiResult.HttpError && result.code == "RECIPIENT_UNAVAILABLE" ->
                PairingOutcome.Failed(PairingError.PEER_UNAVAILABLE)
            else -> PairingOutcome.Failed(PairingError.UNAVAILABLE)
        }
    }
}
