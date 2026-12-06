package mby.selfpush.core.data

import kotlinx.serialization.Serializable

/*
 * Browsing SMS (T12b). A phone that shares its SMS tells its paired devices
 * so, and they show an SMS tab. Opening it asks the phone for its recent
 * conversations, and opening a conversation asks for its latest messages;
 * the phone answers from its own SMS store. The answers live only in memory
 * on the asking device: the phone stays the only place the texts are kept.
 */

/** The envelope payload type for "this phone shares its SMS" (or no longer does). */
internal const val SMS_SHARE_TYPE = "sms-share"

/** A question to a sharing phone about its conversations or messages. */
internal const val SMS_QUERY_TYPE = "sms-query"

/** The sharing phone's answer to [SMS_QUERY_TYPE]. */
internal const val SMS_ANSWER_TYPE = "sms-answer"

/** A question or answer that takes longer than this is no use: the screen has given up waiting. */
internal const val SMS_QUERY_LIFETIME_SECONDS = 2L * 60

/** The notice waits on the server for a device that is offline, almost as long as the server keeps anything. */
internal const val SMS_SHARE_LIFETIME_SECONDS = 6L * 24 * 60 * 60

/** A SIM of the sharing phone: its subscription id there and its name, such as the carrier. */
@Serializable
data class SmsSim(val id: Int, val name: String)

@Serializable
internal data class SmsShareNotice(
    val v: Int = 1,
    val on: Boolean,
    val sims: List<SmsSim> = emptyList(),
    val defaultSim: Int? = null,
)

/** A conversation as the sharing phone lists it: [snippet] is its last message, [at] its time. */
@Serializable
data class SmsConversation(
    val thread: Long,
    val address: String,
    val name: String? = null,
    val snippet: String,
    val at: Long,
    /** The last message was sent from the phone. */
    val mine: Boolean = false,
    val unread: Boolean = false,
    /** The SIM the conversation last used. */
    val sim: Int? = null,
)

@Serializable
enum class SmsMessageState { RECEIVED, SENT, SENDING, FAILED }

/** A message in a conversation; [mms] marks a picture or other MMS, whose [text] is only its text part. */
@Serializable
data class SmsMessage(
    val id: Long,
    val text: String,
    val at: Long,
    val state: SmsMessageState = SmsMessageState.RECEIVED,
    val sim: Int? = null,
    val mms: Boolean = false,
)

/** A contact's phone number on the sharing phone; [label] is its type there, such as Mobile. */
@Serializable
data class SmsContact(val name: String, val number: String, val label: String? = null)

/**
 * Asks for contacts matching [search] when it is set; otherwise for the recent
 * conversations when [thread] is null, or that conversation's messages before [before].
 */
@Serializable
internal data class SmsQuery(
    val v: Int = 1,
    val id: String,
    val thread: Long? = null,
    val before: Long? = null,
    val search: String? = null,
    val sentAt: Long,
)

@Serializable
enum class SmsAnswerOutcome {
    OK,

    /** The phone no longer shares its SMS, or Android stopped letting Selfpush read them. */
    NOT_ALLOWED,

    /** The question reached the phone too late. */
    EXPIRED,
}

/** [more] says there are older conversations or messages than these. */
@Serializable
internal data class SmsAnswer(
    val v: Int = 1,
    val query: String,
    val outcome: SmsAnswerOutcome,
    val conversations: List<SmsConversation>? = null,
    val messages: List<SmsMessage>? = null,
    val contacts: List<SmsContact>? = null,
    val more: Boolean = false,
    val sims: List<SmsSim>? = null,
    val defaultSim: Int? = null,
)

/** What this device knows about a paired phone that shares its SMS. */
@Serializable
internal data class SharingPhoneRecord(val sims: List<SmsSim> = emptyList(), val defaultSim: Int? = null)

/** A paired phone that shares its SMS with this device. */
data class SharingPhone(val id: String, val name: String, val sims: List<SmsSim>, val defaultSim: Int?)

/** A sharing phone answered question [queryId]. Newest first in both lists. */
data class SmsReply(
    val from: String,
    val queryId: String,
    val outcome: SmsAnswerOutcome,
    val conversations: List<SmsConversation>,
    val messages: List<SmsMessage>,
    val more: Boolean,
    val contacts: List<SmsContact> = emptyList(),
)

/** How a text sent from this device went, by the command id [SmsRepository.reply] returned. */
data class SmsSendResult(val from: String, val commandId: String, val outcome: SmsOutcome, val code: Int?)

/** Reads this phone's SMS store. Implemented by the app; each returns null when Android doesn't allow it. */
interface SmsStore {
    /** The [limit] most recent conversations, newest first. */
    fun conversations(limit: Int): List<SmsConversation>?

    /** Up to [limit] messages of [thread] older than [before] (all when null), newest first. */
    fun messages(thread: Long, before: Long?, limit: Int): List<SmsMessage>?

    /** Up to [limit] phone numbers of contacts whose name or number matches [search]; empty when contacts can't be read. */
    fun contacts(search: String, limit: Int): List<SmsContact>

    fun sims(): List<SmsSim>

    fun defaultSim(): Int?

    /** The conversation Android files texts to [address] under, or null when it can't tell. */
    fun threadOf(address: String): Long?

    /** The name [address] has in this phone's contacts, or null. */
    fun nameOf(address: String): String?
}

/**
 * A text this phone sent for another device. Android 17 hides the copy it
 * stores from apps that aren't the default SMS app, this one included, so
 * the phone keeps its own to show in answers. [outcome] is null until
 * Android reports on the send.
 */
@Serializable
internal data class SentSms(
    val id: String,
    val thread: Long,
    val to: String,
    val text: String,
    val at: Long,
    val sim: Int? = null,
    val outcome: SmsOutcome? = null,
)

internal object SmsBrowse {
    const val CONVERSATIONS = 50
    const val MESSAGES = 100
    const val SNIPPET = 120
    const val CONTACTS = 20
    const val MAX_SEARCH = 64

    /** Room for the envelope's own fields under [mby.selfpush.core.crypto.Envelopes.MAX_BODY_SIZE]. */
    const val MAX_ANSWER_BYTES = 15 * 1024

    fun encode(notice: SmsShareNotice): String = Mirror.json.encodeToString(SmsShareNotice.serializer(), notice)

    fun encode(query: SmsQuery): String = Mirror.json.encodeToString(SmsQuery.serializer(), query)

    fun encode(answer: SmsAnswer): String = Mirror.json.encodeToString(SmsAnswer.serializer(), answer)

    fun decodeNotice(body: ByteArray) = SmsWire.decode(SmsShareNotice.serializer(), body)?.takeIf { it.v == 1 }

    fun decodeQuery(body: ByteArray) = SmsWire.decode(SmsQuery.serializer(), body)?.takeIf { it.v == 1 }

    fun decodeAnswer(body: ByteArray) = SmsWire.decode(SmsAnswer.serializer(), body)?.takeIf { it.v == 1 }

    /** A sent text and a stored one are the same when they match within this, in milliseconds. */
    private const val SAME_SEND_MS = 2 * 60 * 1000L

    /**
     * Adds the texts this phone sent to [conversations], which Android may not
     * show: a newer sent text becomes its conversation's last message, and one
     * to a conversation not listed adds it. Newest first.
     */
    fun withSent(conversations: List<SmsConversation>, sent: List<SentSms>, name: (String) -> String?): List<SmsConversation> {
        if (sent.isEmpty()) return conversations
        val byThread = conversations.associateBy { it.thread }.toMutableMap()
        for ((thread, texts) in sent.groupBy { it.thread }) {
            val last = texts.maxBy { it.at }
            val known = byThread[thread]
            byThread[thread] = when {
                known == null -> SmsConversation(
                    thread = thread, address = last.to, name = name(last.to),
                    snippet = last.text.take(SNIPPET), at = last.at, mine = true, sim = last.sim,
                )
                // Android shows it, or something newer.
                known.at >= last.at || (known.mine && known.snippet == last.text.take(SNIPPET)) -> known
                else -> known.copy(snippet = last.text.take(SNIPPET), at = last.at, mine = true, sim = last.sim ?: known.sim)
            }
        }
        return byThread.values.sortedByDescending { it.at }
    }

    /**
     * Adds the texts this phone sent to [thread] before [before] to [messages],
     * leaving out any Android already shows. Newest first.
     */
    fun withSent(messages: List<SmsMessage>, sent: List<SentSms>, thread: Long, before: Long?): List<SmsMessage> {
        val mine = sent.filter { s ->
            s.thread == thread && (before == null || s.at < before) &&
                messages.none { m -> m.state != SmsMessageState.RECEIVED && m.text == s.text && kotlin.math.abs(m.at - s.at) < SAME_SEND_MS }
        }
        if (mine.isEmpty()) return messages
        return (messages + mine.map { it.toMessage() }).sortedByDescending { it.at }
    }

    private fun SentSms.toMessage() = SmsMessage(
        // Negative, so it never collides with an id from Android's store.
        id = -1L - (id.hashCode().toLong() and 0x7fffffffL),
        text = text,
        at = at,
        state = when (outcome) {
            null -> SmsMessageState.SENDING
            SmsOutcome.FAILED, SmsOutcome.NOT_ALLOWED, SmsOutcome.EXPIRED -> SmsMessageState.FAILED
            // UNKNOWN: the app stopped before Android reported; it almost always went.
            SmsOutcome.SENT, SmsOutcome.UNKNOWN -> SmsMessageState.SENT
        },
        sim = sim,
    )

    /**
     * Encodes [answer], leaving out the oldest conversations or messages until
     * it fits in one envelope; then [SmsAnswer.more] is set, so the asker can
     * fetch the rest with Load older.
     */
    fun fit(answer: SmsAnswer): String {
        var current = answer
        while (true) {
            val encoded = encode(current)
            if (encoded.encodeToByteArray().size <= MAX_ANSWER_BYTES) return encoded
            val conversations = current.conversations.orEmpty()
            val messages = current.messages.orEmpty()
            val contacts = current.contacts.orEmpty()
            current = when {
                contacts.size > 1 -> current.copy(contacts = contacts.dropLast(maxOf(1, contacts.size / 4)))
                messages.size > 1 -> current.copy(messages = messages.dropLast(maxOf(1, messages.size / 4)), more = true)
                conversations.size > 1 -> current.copy(conversations = conversations.dropLast(maxOf(1, conversations.size / 4)), more = true)
                // One message too long for an envelope: keep its start.
                messages.size == 1 -> current.copy(messages = listOf(messages[0].copy(text = messages[0].text.take(messages[0].text.length / 2))))
                else -> return encoded
            }
        }
    }
}

/**
 * Whether two SMS addresses are the same sender, written either way:
 * "+49 151 2345678" and "01512345678" match on their last nine digits. Short
 * codes and named senders must match as written.
 */
fun samePhoneNumber(a: String, b: String): Boolean {
    if (a.equals(b, ignoreCase = true)) return true
    val x = a.filter(Char::isDigit)
    val y = b.filter(Char::isDigit)
    if (x.length < MIN_NUMBER_DIGITS || y.length < MIN_NUMBER_DIGITS) return false
    if (x.length != a.count { it.isLetterOrDigit() } || y.length != b.count { it.isLetterOrDigit() }) return false
    return x.takeLast(MATCH_DIGITS) == y.takeLast(MATCH_DIGITS)
}

private const val MIN_NUMBER_DIGITS = 7
private const val MATCH_DIGITS = 9
