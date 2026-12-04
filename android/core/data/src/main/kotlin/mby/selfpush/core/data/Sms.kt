package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/*
 * SMS sharing (T12a). A phone that shares its SMS sends each new text, sealed,
 * to every paired device, which shows it as a notification with an inline
 * reply. A reply travels back to that phone alone as a command; the phone
 * checks it, records it, hands it to Android at most once and answers with
 * the send's status. Nothing is kept on the other devices: the text lives in
 * the notification, and the server's copy expires after a day.
 */

/** The envelope payload type for a new text, sent to every paired device. */
internal const val SMS_TYPE = "sms"

/** A reply or new text to send from the sharing phone. */
internal const val SMS_SEND_TYPE = "sms-send"

/** The sharing phone's answer to [SMS_SEND_TYPE]. */
internal const val SMS_STATUS_TYPE = "sms-status"

internal const val SMS_LIFETIME_SECONDS = 24L * 60 * 60

/** A text that arrived on the sharing phone. [sim] is its subscription id there. */
@Serializable
data class SmsText(
    val v: Int = 1,
    val id: String,
    val address: String,
    /** The contact name on the sharing phone, if it has one. */
    val name: String? = null,
    val text: String,
    val at: Long,
    val sim: Int? = null,
    /** The SIM's name, such as the carrier, when the phone has more than one. */
    val simName: String? = null,
)

@Serializable
internal data class SmsSendCommand(
    val v: Int = 1,
    val id: String,
    val to: String,
    val text: String,
    val sim: Int? = null,
    val sentAt: Long,
)

/** How a send went. Never "delivered": delivery reports can't be trusted. */
@Serializable
enum class SmsOutcome {
    SENT,
    FAILED,

    /** The phone stopped sharing its SMS. */
    NOT_ALLOWED,

    /** It reached the phone too late. */
    EXPIRED,

    /** The phone stopped while sending; it may or may not have gone. */
    UNKNOWN,
}

/** [code] is Android's SmsManager result code when a send failed. */
@Serializable
internal data class SmsStatus(val v: Int = 1, val command: String, val to: String, val outcome: SmsOutcome, val code: Int? = null)

/** A send this phone took on; [outcome] stays null until Android reports it. */
@Serializable
internal data class HandledSend(val from: String, val to: String, val outcome: SmsOutcome? = null, val atSeconds: Long)

/** SMS sharing state in [LocalState]; cleared with the session. */
@Serializable
internal data class StoredSms(
    val shareEnabled: Boolean = false,
    val handled: Map<String, HandledSend> = emptyMap(),
    /** The newest message in the phone's SMS store that was looked at. */
    val lastStoreId: Long = 0,
    /** Fingerprints of recently forwarded texts to when they were seen, so a text found twice goes once. */
    val forwarded: Map<String, Long> = emptyMap(),
)

/** Shows texts from other phones and how replies to them went. Implemented by the app. */
interface SmsDisplay {
    fun show(sourceId: String, sourceName: String, text: SmsText)

    /** A reply to [address] is on its way to [sourceName]'s phone. */
    fun sending(sourceId: String, sourceName: String, address: String, text: String)

    fun status(sourceId: String, sourceName: String, address: String, outcome: SmsOutcome, code: Int?)
}

/** Sends a text on this phone. Implemented by the app. */
fun interface SmsSender {
    /**
     * Hands a text to Android, from subscription [sim] or the default one.
     * Android's result arrives later through [SmsRepository.sent]. Returns
     * false when it couldn't be handed over at all.
     */
    fun send(commandId: String, to: String, text: String, sim: Int?): Boolean
}

/** Finds a one-time code in a text, so it can be copied in one tap. */
object SmsCodes {
    // 4 to 8 digits on their own, or 3 and 3 split by a space or a dash; not
    // part of a phone number, a date, a time or an amount.
    private val pattern = Regex("""(?<![\d+\-/:.,])(\d{3}[ -]\d{3}|\d{4,8})(?![\d\-/:]|[.,]\d)""")

    fun find(text: String): String? = pattern.find(text)?.value?.filter(Char::isDigit)
}

internal object SmsWire {
    /** A send that Android hasn't reported on after this long was interrupted. */
    const val RUNNING_SECONDS = 5L * 60
    const val MAX_TEXT = 2000

    /** How long a forwarded text's fingerprint is kept. */
    const val REMEMBER_SECONDS = 24L * 60 * 60

    /** Identifies a text without keeping it: the sender, its timestamp and a hash of the text. */
    fun fingerprint(address: String, sentAtMillis: Long, text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("$address\n$sentAtMillis\n$text".encodeToByteArray())
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest.copyOf(16))
    }

    fun encode(text: SmsText): String = Mirror.json.encodeToString(SmsText.serializer(), text)

    fun encode(command: SmsSendCommand): String = Mirror.json.encodeToString(SmsSendCommand.serializer(), command)

    fun encode(status: SmsStatus): String = Mirror.json.encodeToString(SmsStatus.serializer(), status)

    fun decodeText(body: ByteArray) = decode(SmsText.serializer(), body)?.takeIf { it.v == 1 }

    fun decodeCommand(body: ByteArray) = decode(SmsSendCommand.serializer(), body)?.takeIf { it.v == 1 }

    fun decodeStatus(body: ByteArray) = decode(SmsStatus.serializer(), body)?.takeIf { it.v == 1 }

    private fun <T> decode(serializer: KSerializer<T>, body: ByteArray): T? = try {
        Mirror.json.decodeFromString(serializer, body.decodeToString())
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

@Singleton
class SmsRepository @Inject internal constructor(
    private val store: DataStore<LocalState>,
    private val display: SmsDisplay,
    private val sender: SmsSender,
    private val scheduler: MirrorScheduler,
    private val clock: Clock,
) {
    /** Whether this phone shares its SMS with the paired devices. */
    val shareEnabled: Flow<Boolean> = store.data.map { it.sms.shareEnabled }.distinctUntilChanged()

    /**
     * Turns sharing on or off. [newestStoreId] is the newest message already
     * in the phone's SMS store: only texts after it are shared.
     */
    suspend fun setShareEnabled(on: Boolean, newestStoreId: Long = 0) {
        store.updateData { it.copy(sms = it.sms.copy(shareEnabled = on, lastStoreId = if (on) newestStoreId else 0, forwarded = emptyMap())) }
    }

    /** Where to continue reading the phone's SMS store, or null when not sharing. */
    suspend fun storePosition(): Long? = store.data.first().sms.takeIf { it.shareEnabled }?.lastStoreId

    /**
     * A text arrived on this phone, seen either as Android announced it or in
     * the SMS store. [sentAtMillis] is the sender's timestamp, the same in
     * both. While sharing is on, it goes to every paired device, once.
     */
    suspend fun incoming(
        address: String,
        name: String?,
        text: String,
        sentAtMillis: Long,
        sim: Int?,
        simName: String?,
        storeId: Long? = null,
    ) {
        val now = clock.millis() / 1000
        val key = SmsWire.fingerprint(address, sentAtMillis, text)
        val sms = SmsText(
            id = MirrorActions.newId(), address = address, name = name, text = text.take(SmsWire.MAX_TEXT),
            at = sentAtMillis, sim = sim, simName = simName,
        )
        val out = Outgoing(null, SMS_TYPE, SmsWire.encode(sms), now + SMS_LIFETIME_SECONDS)
        var queued = false
        store.updateData { state ->
            val s = state.sms
            if (state.session == null || !s.shareEnabled) return@updateData state
            val forwarded = s.forwarded.filterValues { it >= now - SmsWire.REMEMBER_SECONDS }
            val position = maxOf(s.lastStoreId, storeId ?: 0)
            if (key in forwarded) return@updateData state.copy(sms = s.copy(forwarded = forwarded, lastStoreId = position))
            queued = true
            state.copy(
                sms = s.copy(forwarded = forwarded + (key to now), lastStoreId = position),
                mirror = state.mirror.copy(outgoing = state.mirror.outgoing + out),
            )
        }
        if (queued) scheduler.send()
    }

    /** The SMS store was read up to [storeId] without anything to share. */
    suspend fun storeRead(storeId: Long) {
        store.updateData { it.copy(sms = it.sms.copy(lastStoreId = maxOf(it.sms.lastStoreId, storeId))) }
    }

    /** The user replied on this device to a text from [sourceId]'s phone. */
    suspend fun reply(sourceId: String, sourceName: String, address: String, text: String, sim: Int?) {
        val command = SmsSendCommand(
            id = MirrorActions.newId(), to = address, text = text.take(SmsWire.MAX_TEXT), sim = sim, sentAt = clock.millis(),
        )
        val now = clock.millis() / 1000
        if (!enqueue(Outgoing(sourceId, SMS_SEND_TYPE, SmsWire.encode(command), now + ACTION_LIFETIME_SECONDS))) return
        display.sending(sourceId, sourceName, address, text)
        scheduler.send()
    }

    /** A text another phone shared. */
    internal suspend fun received(from: String, fromName: String, body: ByteArray) {
        val text = SmsWire.decodeText(body) ?: return
        if (store.data.first().session == null) return
        display.show(from, fromName, text)
    }

    /**
     * Another device asks this phone to send a text. It is recorded before it
     * is handed to Android, so a repeat or a crash can never send it twice.
     */
    internal suspend fun command(from: String, body: ByteArray) {
        val command = SmsWire.decodeCommand(body) ?: return
        recover()
        val now = clock.millis() / 1000
        var fresh = false
        var sharing = false
        store.updateData { state ->
            if (state.session == null) return@updateData state
            val s = state.sms
            val handled = s.handled.filterValues { it.outcome == null || it.atSeconds >= now - MirrorActions.REMEMBER_SECONDS }
            if (command.id in handled) return@updateData state.copy(sms = s.copy(handled = handled))
            fresh = true
            sharing = s.shareEnabled
            state.copy(sms = s.copy(handled = handled + (command.id to HandledSend(from, command.to, null, now))))
        }
        if (!fresh) return
        val age = clock.millis() - command.sentAt
        when {
            !sharing -> finish(command.id, SmsOutcome.NOT_ALLOWED, null)
            age > ACTION_LIFETIME_SECONDS * 1000 || age < -MirrorActions.CLOCK_SKEW_MILLIS -> finish(command.id, SmsOutcome.EXPIRED, null)
            !sender.send(command.id, command.to, command.text, command.sim) -> finish(command.id, SmsOutcome.FAILED, null)
            // Otherwise Android reports through sent().
        }
    }

    /** Android reported on a send: [code] is null when it left the phone. */
    suspend fun sent(commandId: String, code: Int?) {
        finish(commandId, if (code == null) SmsOutcome.SENT else SmsOutcome.FAILED, code)
    }

    /** Sends whose result never came, because the app was stopped: their outcome is unknown. */
    suspend fun recover() {
        val cutoff = clock.millis() / 1000 - SmsWire.RUNNING_SECONDS
        val stuck = store.data.first().sms.handled.filterValues { it.outcome == null && it.atSeconds < cutoff }
        for (id in stuck.keys) finish(id, SmsOutcome.UNKNOWN, null)
    }

    /** The sharing phone answered a reply sent from here. */
    internal suspend fun status(from: String, fromName: String, body: ByteArray) {
        val status = SmsWire.decodeStatus(body) ?: return
        if (store.data.first().session == null) return
        display.status(from, fromName, status.to, status.outcome, status.code)
    }

    private suspend fun finish(commandId: String, outcome: SmsOutcome, code: Int?) {
        var queued = false
        store.updateData { state ->
            val record = state.sms.handled[commandId] ?: return@updateData state
            if (record.outcome != null) return@updateData state
            val now = clock.millis() / 1000
            val status = SmsStatus(command = commandId, to = record.to, outcome = outcome, code = code)
            queued = true
            state.copy(
                sms = state.sms.copy(handled = state.sms.handled + (commandId to record.copy(outcome = outcome))),
                mirror = state.mirror.copy(
                    outgoing = state.mirror.outgoing +
                        Outgoing(record.from, SMS_STATUS_TYPE, SmsWire.encode(status), now + ACTION_LIFETIME_SECONDS),
                ),
            )
        }
        if (queued) scheduler.send()
    }

    /** Queues a payload in the relay queue that the mirroring worker sends. */
    private suspend fun enqueue(out: Outgoing): Boolean {
        var queued = false
        store.updateData { state ->
            if (state.session == null) return@updateData state
            queued = true
            state.copy(mirror = state.mirror.copy(outgoing = state.mirror.outgoing + out))
        }
        return queued
    }
}
