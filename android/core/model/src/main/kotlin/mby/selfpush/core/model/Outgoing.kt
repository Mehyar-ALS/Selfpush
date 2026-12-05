package mby.selfpush.core.model

import java.net.URI
import java.net.URISyntaxException
import java.time.Instant

/** One of the account's active devices, as a place to send to. */
/** Another device of the account; [color] is the one all the account's devices show it in, null until one is chosen. */
data class AccountDevice(val id: String, val name: String, val color: String? = null)

/** Where a push from this phone goes. */
sealed interface SendTarget {
    /** Every other active device; the push is on the website even when there are none. */
    data object AllDevices : SendTarget

    data class Device(val id: String, val name: String) : SendTarget
}

/** A push this phone is about to send. */
data class OutgoingPush(
    val type: PushType,
    val title: String,
    val body: String,
    val url: String?,
    /** Set for file pushes only. */
    val file: OutgoingFile? = null,
)

/**
 * A file waiting to be sent. [path] is the app's own copy: what another app
 * shares is readable only while the share screen is open.
 */
data class OutgoingFile(
    val path: String,
    val name: String,
    val mediaType: String,
    val size: Long,
    /** Lowercase hex of the copy; the server checks the upload against it. */
    val sha256: String,
)

enum class OutboxState { PENDING, SENDING, FAILED }

/**
 * A send that has not reached the server yet, or that the server refused.
 * Once the server has it, it is an ordinary [InboxPush]. [key] is the
 * idempotency key every attempt reuses, so a retry never sends it twice.
 */
data class OutboxEntry(
    val key: String,
    val push: OutgoingPush,
    val target: SendTarget,
    val state: OutboxState,
    /** Why the server refused it; null while it is still being sent or when it [expired]. */
    val error: String?,
    val createdAt: Instant,
    /** The server's upload for the push's file once reserved; every attempt reuses it while it lasts. */
    val uploadId: String? = null,
) {
    /**
     * Not sent before the server would forget its key, so it is never resent:
     * it may have arrived already, and a resend could make a second copy.
     */
    val expired: Boolean get() = state == OutboxState.FAILED && error == null
}

/** The server's limits, so a share that can never be accepted is caught before it is queued. */
object PushLimits {
    const val MAX_TITLE = 200
    const val MAX_BODY = 10_000
    const val MAX_URL = 2048
}

/**
 * Turns a shared file, and any text shared with it, into a push. The file's
 * name stands in for the title unless the sharing app gave a subject.
 */
fun sharedFilePush(file: OutgoingFile, text: String?, subject: String?): OutgoingPush =
    OutgoingPush(PushType.FILE, cleanTitle(subject.orEmpty()), text.orEmpty().replace("\r\n", "\n").trim(), null, file)

/**
 * Turns shared text into a push. Text holding exactly one web address becomes
 * a link titled with [subject] (Chrome shares the page title there), keeping
 * any words around the address as its body. Anything else becomes a note.
 * Returns null when there is nothing to send.
 */
fun parseSharedText(text: String?, subject: String?): OutgoingPush? {
    val content = text.orEmpty().replace("\r\n", "\n").trim()
    val title = cleanTitle(subject.orEmpty())
    val urls = WEB_ADDRESS.findAll(content).map { trimTrailing(it.value) }.toList()
    val url = urls.distinct().singleOrNull()?.takeIf(::isWebAddress)
    if (url != null) {
        val rest = content.replace(url, "").trim()
        // A bare link has no body. Apps such as YouTube put the subject before the link; that is the title already.
        val body = if (rest.none(Char::isLetterOrDigit) || rest == title) "" else content
        return OutgoingPush(PushType.LINK, title, body, url)
    }
    return when {
        content.isNotEmpty() -> OutgoingPush(PushType.NOTE, title, content, null)
        title.isNotEmpty() -> OutgoingPush(PushType.NOTE, "", title, null)
        else -> null
    }
}

/** True when the server would refuse the push for its size. */
val OutgoingPush.tooLong: Boolean
    get() = body.codePointCount(0, body.length) > PushLimits.MAX_BODY

private val WEB_ADDRESS = Regex("""(?i)\bhttps?://\S+""")

/** Sentence punctuation after a link is not part of it; a closing bracket is only if it opened inside. */
private fun trimTrailing(url: String): String {
    var end = url.length
    while (end > 0) {
        val c = url[end - 1]
        val unmatched = when (c) {
            ')' -> url.take(end).count { it == '(' } < url.take(end).count { it == ')' }
            ']' -> url.take(end).count { it == '[' } < url.take(end).count { it == ']' }
            else -> c in ".,;:!?'\"<>"
        }
        if (!unmatched) break
        end--
    }
    return url.take(end)
}

private fun isWebAddress(url: String): Boolean {
    if (url.length > PushLimits.MAX_URL) return false
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        return false
    }
    return uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null
}

/** Mirrors the server: control characters become spaces, runs of space collapse, and long titles are cut. */
private fun cleanTitle(raw: String): String {
    val cleaned = raw.map { if (it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()) ' ' else it }
        .joinToString("")
        .split(Regex("\\s+"))
        .filter(String::isNotEmpty)
        .joinToString(" ")
    if (cleaned.codePointCount(0, cleaned.length) <= PushLimits.MAX_TITLE) return cleaned
    return cleaned.substring(0, cleaned.offsetByCodePoints(0, PushLimits.MAX_TITLE)).trimEnd()
}
