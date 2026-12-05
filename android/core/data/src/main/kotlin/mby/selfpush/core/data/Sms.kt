package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.security.GeneralSecurityException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.coroutines.withContext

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
    /** The paired devices told that this phone shares, so a device paired later is told too. */
    val announcedTo: Set<String> = emptySet(),
    /** Paired phones that share their SMS with this device. */
    val sharing: Map<String, SharingPhoneRecord> = emptyMap(),
    /**
     * Texts shared with this device in the last day, shown while their phone
     * doesn't answer: a list of [RecentSms] sealed with the device's Keystore
     * key, so no text is on disk in the clear. Null when there are none.
     */
    val recent: String? = null,
    /**
     * Texts this phone sent for other devices, newest last: a list of
     * [SentSms] sealed like [recent]. Null when there are none.
     */
    val sent: String? = null,
)

/** A text a sharing phone sent here, kept for [SmsRepository.RECENT_FOR_MS]. */
@Serializable
internal data class RecentSms(val from: String, val text: SmsText, val receivedAt: Long)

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

    fun <T> decode(serializer: KSerializer<T>, body: ByteArray): T? = try {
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
    private val smsStore: SmsStore,
    private val cipher: KeyCipher,
) {
    private val replyFlow = MutableSharedFlow<SmsReply>(extraBufferCapacity = 16)
    private val sendResultFlow = MutableSharedFlow<SmsSendResult>(extraBufferCapacity = 16)

    /** Answers from sharing phones to questions asked here; nothing of them is kept. */
    val replies: SharedFlow<SmsReply> = replyFlow.asSharedFlow()

    /** How texts sent from here went. */
    val sendResults: SharedFlow<SmsSendResult> = sendResultFlow.asSharedFlow()

    /** Paired phones that share their SMS with this device, by name. */
    val sharingPhones: Flow<List<SharingPhone>> = store.data.map { state ->
        val names = state.pairedDevices.associate { it.deviceId to it.name }
        state.sms.sharing.mapNotNull { (id, record) ->
            names[id]?.let { SharingPhone(id, it, record.sims, record.defaultSim) }
        }.sortedBy { it.name }
    }.distinctUntilChanged()

    /**
     * New texts [phoneId] shared here in the last day, newest first. They show
     * in the SMS tab while that phone doesn't answer; nothing older is kept.
     */
    fun recentTexts(phoneId: String): Flow<List<SmsText>> = store.data
        .map { it.sms.recent to it.session?.deviceId }
        .distinctUntilChanged()
        .map { (sealed, me) ->
            val since = clock.millis() - RECENT_FOR_MS
            openRecent(sealed, me).filter { it.from == phoneId && it.receivedAt > since }.map { it.text }.sortedByDescending { it.at }
        }
        .flowOn(Dispatchers.Default)
        .distinctUntilChanged()

    /** Whether this phone shares its SMS with the paired devices. */
    val shareEnabled: Flow<Boolean> = store.data.map { it.sms.shareEnabled }.distinctUntilChanged()

    /**
     * Turns sharing on or off. [newestStoreId] is the newest message already
     * in the phone's SMS store: only texts after it are shared.
     */
    suspend fun setShareEnabled(on: Boolean, newestStoreId: Long = 0) {
        val notice = if (on) shareNotice() else SmsShareNotice(on = false)
        val now = clock.millis() / 1000
        var queued = false
        store.updateData { state ->
            val s = state.sms
            val changed = s.shareEnabled != on
            val paired = state.pairedDevices.mapTo(HashSet()) { it.deviceId }
            // Every paired device hears of the change; turning off reaches those that were told.
            val tell = changed && state.session != null && (on || s.announcedTo.isNotEmpty())
            queued = tell
            state.copy(
                sms = s.copy(
                    shareEnabled = on,
                    lastStoreId = if (on) newestStoreId else 0,
                    forwarded = emptyMap(),
                    announcedTo = if (on) paired else emptySet(),
                ),
                mirror = if (tell) {
                    state.mirror.copy(outgoing = state.mirror.outgoing + Outgoing(null, SMS_SHARE_TYPE, SmsBrowse.encode(notice), now + SMS_SHARE_LIFETIME_SECONDS))
                } else {
                    state.mirror
                },
            )
        }
        if (queued) scheduler.send()
    }

    /** Tells devices paired since sharing was turned on that this phone shares. */
    suspend fun announce() {
        val start = store.data.first()
        if (!start.sms.shareEnabled || start.pairedDevices.all { it.deviceId in start.sms.announcedTo }) return
        val notice = SmsBrowse.encode(shareNotice())
        val now = clock.millis() / 1000
        var queued = false
        store.updateData { state ->
            val s = state.sms
            if (state.session == null || !s.shareEnabled) return@updateData state
            val paired = state.pairedDevices.mapTo(HashSet()) { it.deviceId }
            val fresh = paired - s.announcedTo
            if (fresh.isEmpty()) return@updateData state
            queued = true
            state.copy(
                sms = s.copy(announcedTo = paired),
                mirror = state.mirror.copy(
                    outgoing = state.mirror.outgoing + fresh.map { Outgoing(it, SMS_SHARE_TYPE, notice, now + SMS_SHARE_LIFETIME_SECONDS) },
                ),
            )
        }
        if (queued) scheduler.send()
    }

    private suspend fun shareNotice() = withContext(Dispatchers.IO) {
        SmsShareNotice(on = true, sims = smsStore.sims(), defaultSim = smsStore.defaultSim())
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

    /**
     * The user wrote to [address] on this device, to be sent from
     * [sourceId]'s phone. Returns the command id its result comes back under
     * in [sendResults], or null when signed out.
     */
    suspend fun reply(sourceId: String, sourceName: String, address: String, text: String, sim: Int?): String? {
        val command = SmsSendCommand(
            id = MirrorActions.newId(), to = address, text = text.take(SmsWire.MAX_TEXT), sim = sim, sentAt = clock.millis(),
        )
        val now = clock.millis() / 1000
        if (!enqueue(Outgoing(sourceId, SMS_SEND_TYPE, SmsWire.encode(command), now + ACTION_LIFETIME_SECONDS))) return null
        display.sending(sourceId, sourceName, address, text)
        scheduler.send()
        return command.id
    }

    /**
     * Asks [phoneId] for its recent conversations, or with [thread] for that
     * conversation's messages older than [before]. Returns the question's id
     * its answer comes back under in [replies], or null when signed out.
     */
    suspend fun ask(phoneId: String, thread: Long? = null, before: Long? = null, search: String? = null): String? {
        val query = SmsQuery(
            id = MirrorActions.newId(), thread = thread, before = before, search = search?.take(SmsBrowse.MAX_SEARCH), sentAt = clock.millis(),
        )
        val now = clock.millis() / 1000
        if (!enqueue(Outgoing(phoneId, SMS_QUERY_TYPE, SmsBrowse.encode(query), now + SMS_QUERY_LIFETIME_SECONDS))) return null
        scheduler.send()
        return query.id
    }

    /** A text another phone shared; that phone shares, even if its notice never arrived. */
    internal suspend fun received(from: String, fromName: String, body: ByteArray) {
        val text = SmsWire.decodeText(body) ?: return
        if (store.data.first().session == null) return
        markSharing(from, null)
        keepRecent(from, text)
        display.show(from, fromName, text)
    }

    /** A paired phone started or stopped sharing its SMS. */
    internal suspend fun notice(from: String, body: ByteArray) {
        val notice = SmsBrowse.decodeNotice(body) ?: return
        if (notice.on) {
            markSharing(from, SharingPhoneRecord(notice.sims, notice.defaultSim))
        } else {
            stopSharing(from)
        }
    }

    /** Keeps [text] for a day; a text that comes twice is kept once. */
    private suspend fun keepRecent(from: String, text: SmsText) {
        val now = clock.millis()
        withContext(Dispatchers.Default) {
            updateRecent { recent ->
                recent.filter { it.receivedAt > now - RECENT_FOR_MS && !(it.from == from && it.text.id == text.id) } +
                    RecentSms(from, text, now)
            }
        }
    }

    /** [from] no longer shares with this device: forget it and the texts it shared. */
    private suspend fun stopSharing(from: String) {
        store.updateData { it.copy(sms = it.sms.copy(sharing = it.sms.sharing - from)) }
        withContext(Dispatchers.Default) { updateRecent { recent -> recent.filterNot { it.from == from } } }
    }

    /** Opens, changes and seals the recent texts again. Without the Keystore they are left as they are. */
    private suspend fun updateRecent(change: (List<RecentSms>) -> List<RecentSms>) {
        try {
            store.updateData { state ->
                val me = state.session?.deviceId ?: return@updateData state
                val before = openRecent(state.sms.recent, me)
                val after = change(before).takeLast(MAX_RECENT)
                if (after == before) return@updateData state
                val sealed = if (after.isEmpty()) null else cipher.seal(recentJson.encodeToString(recentSerializer, after).encodeToByteArray(), recentAad(me))
                state.copy(sms = state.sms.copy(recent = sealed))
            }
        } catch (_: GeneralSecurityException) {
            // The text still shows as a notification; it just isn't kept for the tab.
        }
    }

    private fun openRecent(sealed: String?, me: String?): List<RecentSms> {
        if (sealed == null || me == null) return emptyList()
        val plain = try {
            cipher.open(sealed, recentAad(me))
        } catch (_: GeneralSecurityException) {
            null
        } ?: return emptyList()
        return try {
            recentJson.decodeFromString(recentSerializer, plain.decodeToString())
        } catch (_: SerializationException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    /** Binds the sealed texts to this enrollment, so they never open for another. */
    private fun recentAad(me: String) = "selfpush-sms-recent:$me".encodeToByteArray()

    private suspend fun keepSent(text: SentSms) = updateSent { sent -> sent.filterNot { it.id == text.id } + text }

    /** Opens, changes and seals the sent texts again, keeping the newest [MAX_SENT]. Without the Keystore they are left as they are. */
    private suspend fun updateSent(change: (List<SentSms>) -> List<SentSms>) = withContext(Dispatchers.Default) {
        try {
            store.updateData { state ->
                val me = state.session?.deviceId ?: return@updateData state
                val before = openSent(state.sms.sent, me)
                val after = change(before).takeLast(MAX_SENT)
                if (after == before) return@updateData state
                val sealed = if (after.isEmpty()) null else cipher.seal(recentJson.encodeToString(sentSerializer, after).encodeToByteArray(), sentAad(me))
                state.copy(sms = state.sms.copy(sent = sealed))
            }
        } catch (_: GeneralSecurityException) {
            // The text is still sent; it just won't show in answers on Android 17.
        }
    }

    private fun openSent(sealed: String?, me: String?): List<SentSms> {
        if (sealed == null || me == null) return emptyList()
        val plain = try {
            cipher.open(sealed, sentAad(me))
        } catch (_: GeneralSecurityException) {
            null
        } ?: return emptyList()
        return try {
            recentJson.decodeFromString(sentSerializer, plain.decodeToString())
        } catch (_: SerializationException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    private fun sentAad(me: String) = "selfpush-sms-sent:$me".encodeToByteArray()

    private suspend fun markSharing(from: String, record: SharingPhoneRecord?) {
        store.updateData { state ->
            if (state.session == null) return@updateData state
            val current = state.sms.sharing[from]
            val next = record ?: current ?: SharingPhoneRecord()
            if (current == next) return@updateData state
            state.copy(sms = state.sms.copy(sharing = state.sms.sharing + (from to next)))
        }
    }

    /** Another device asks this phone about its conversations; the answer goes to it alone. */
    internal suspend fun query(from: String, body: ByteArray) {
        val query = SmsBrowse.decodeQuery(body) ?: return
        val state = store.data.first()
        if (state.session == null) return
        val age = clock.millis() - query.sentAt
        val answer = when {
            !state.sms.shareEnabled -> SmsAnswer(query = query.id, outcome = SmsAnswerOutcome.NOT_ALLOWED)
            age > SMS_QUERY_LIFETIME_SECONDS * 1000 || age < -MirrorActions.CLOCK_SKEW_MILLIS ->
                SmsAnswer(query = query.id, outcome = SmsAnswerOutcome.EXPIRED)
            else -> {
                val sent = withContext(Dispatchers.Default) { openSent(state.sms.sent, state.session.deviceId) }
                withContext(Dispatchers.IO) { look(query, sent) }
            }
        }
        val now = clock.millis() / 1000
        if (enqueue(Outgoing(from, SMS_ANSWER_TYPE, SmsBrowse.fit(answer), now + SMS_QUERY_LIFETIME_SECONDS))) scheduler.send()
    }

    private fun look(query: SmsQuery, sent: List<SentSms>): SmsAnswer {
        val notAllowed = SmsAnswer(query = query.id, outcome = SmsAnswerOutcome.NOT_ALLOWED)
        if (query.search != null) {
            val search = query.search.take(SmsBrowse.MAX_SEARCH).trim()
            val contacts = if (search.isEmpty()) emptyList() else smsStore.contacts(search, SmsBrowse.CONTACTS)
            return SmsAnswer(query = query.id, outcome = SmsAnswerOutcome.OK, contacts = contacts.take(SmsBrowse.CONTACTS))
        }
        return if (query.thread == null) {
            val listed = smsStore.conversations(SmsBrowse.CONVERSATIONS + 1) ?: return notAllowed
            val found = SmsBrowse.withSent(listed, sent, smsStore::nameOf)
            SmsAnswer(
                query = query.id,
                outcome = SmsAnswerOutcome.OK,
                conversations = found.take(SmsBrowse.CONVERSATIONS).map { it.copy(snippet = it.snippet.take(SmsBrowse.SNIPPET)) },
                more = found.size > SmsBrowse.CONVERSATIONS,
                sims = smsStore.sims(),
                defaultSim = smsStore.defaultSim(),
            )
        } else {
            val stored = smsStore.messages(query.thread, query.before, SmsBrowse.MESSAGES + 1) ?: return notAllowed
            val found = SmsBrowse.withSent(stored, sent, query.thread, query.before)
            SmsAnswer(
                query = query.id,
                outcome = SmsAnswerOutcome.OK,
                messages = found.take(SmsBrowse.MESSAGES).map { it.copy(text = it.text.take(SmsWire.MAX_TEXT)) },
                more = found.size > SmsBrowse.MESSAGES,
            )
        }
    }

    /** A sharing phone answered a question asked here. */
    internal suspend fun answer(from: String, body: ByteArray) {
        val answer = SmsBrowse.decodeAnswer(body) ?: return
        if (store.data.first().session == null) return
        when (answer.outcome) {
            SmsAnswerOutcome.OK -> markSharing(from, answer.sims?.let { SharingPhoneRecord(it, answer.defaultSim) })
            SmsAnswerOutcome.NOT_ALLOWED -> stopSharing(from)
            SmsAnswerOutcome.EXPIRED -> Unit
        }
        replyFlow.emit(
            SmsReply(
                from, answer.query, answer.outcome, answer.conversations.orEmpty(), answer.messages.orEmpty(), answer.more,
                answer.contacts.orEmpty(),
            ),
        )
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
            else -> {
                // Kept first, so Android's report on the send always finds it.
                val thread = withContext(Dispatchers.IO) { smsStore.threadOf(command.to) }
                if (thread != null) keepSent(SentSms(command.id, thread, command.to, command.text, clock.millis(), command.sim))
                if (!sender.send(command.id, command.to, command.text, command.sim)) finish(command.id, SmsOutcome.FAILED, null)
                // Otherwise Android reports through sent().
            }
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
        sendResultFlow.emit(SmsSendResult(from, status.command, status.outcome, status.code))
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
        if (queued) {
            scheduler.send()
            updateSent { sent -> sent.map { if (it.id == commandId && it.outcome == null) it.copy(outcome = outcome) else it } }
        }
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

    companion object {
        /** How long a shared text stays on the receiving device, like the envelope that brought it. */
        const val RECENT_FOR_MS = SMS_LIFETIME_SECONDS * 1000
        internal const val MAX_RECENT = 300
        private val recentSerializer = ListSerializer(RecentSms.serializer())
        private val sentSerializer = ListSerializer(SentSms.serializer())

        /** The sent texts kept to show in answers; older ones only show while Android lists them. */
        internal const val MAX_SENT = 500
        private val recentJson = Json { ignoreUnknownKeys = true }
    }
}
