package mby.selfpush.notificationspike

import java.security.MessageDigest

/** One action on a notification, as the listener saw it. */
data class SeenAction(val title: String?, val remoteInputs: Int, val semanticAction: Int)

/** One notification, as the listener saw it, before anything is logged. */
data class Seen(
    val packageName: String,
    val key: String,
    val title: String?,
    val text: String?,
    val ongoing: Boolean,
    val groupSummary: Boolean,
    val visibility: Int,
    val category: String?,
    val actions: List<SeenAction>,
)

/**
 * Turns what the listener saw into a log line. Only this app's test
 * notifications and those posted from adb (`com.android.shell`) are synthetic,
 * so only their text is shown; for every other app the line holds metadata
 * and lengths, never content.
 */
object Facts {
    const val SHELL_PACKAGE = "com.android.shell"

    fun isSynthetic(packageName: String, ownPackage: String) =
        packageName == ownPackage || packageName == SHELL_PACKAGE

    /** A short, stable stand-in for a key, which can contain a conversation tag. */
    fun keyTag(key: String): String =
        MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
            .take(4).joinToString("") { "%02x".format(it) }

    fun describe(seen: Seen, ownPackage: String): String {
        val synthetic = isSynthetic(seen.packageName, ownPackage)
        val parts = mutableListOf(seen.packageName, "key#" + keyTag(seen.key))
        if (synthetic) {
            parts += "title=" + quote(seen.title)
            parts += "text=" + quote(seen.text)
        } else {
            parts += "title=" + length(seen.title)
            parts += "text=" + length(seen.text)
        }
        parts += "vis=" + visibilityName(seen.visibility)
        seen.category?.let { parts += "cat=$it" }
        if (seen.ongoing) parts += "ongoing"
        if (seen.groupSummary) parts += "group-summary"
        parts += "actions=[" + seen.actions.joinToString(", ") { describe(it, synthetic) } + "]"
        return parts.joinToString(" ")
    }

    private fun describe(action: SeenAction, synthetic: Boolean): String {
        val name = if (synthetic) quote(action.title) else semanticName(action.semanticAction)
        return if (action.remoteInputs > 0) "$name+input" else name
    }

    private fun quote(value: String?) = if (value == null) "none" else "\"$value\""

    private fun length(value: String?) = if (value.isNullOrEmpty()) "none" else "${value.length} chars"

    fun visibilityName(visibility: Int) = when (visibility) {
        1 -> "public"
        0 -> "private"
        -1 -> "secret"
        else -> visibility.toString()
    }

    fun semanticName(semantic: Int) = when (semantic) {
        0 -> "action"
        1 -> "reply"
        2 -> "mark-read"
        3 -> "mark-unread"
        4 -> "delete"
        5 -> "archive"
        6 -> "mute"
        7 -> "unmute"
        8 -> "thumbs-up"
        9 -> "thumbs-down"
        10 -> "call"
        else -> "semantic-$semantic"
    }

    /** NotificationListenerService.REASON_* names, from the platform's values. */
    fun removalReason(reason: Int) = when (reason) {
        1 -> "click"
        2 -> "user-dismissed"
        3 -> "user-cleared-all"
        4 -> "error"
        5 -> "package-changed"
        6 -> "user-stopped"
        7 -> "package-banned"
        8 -> "app-cancelled"
        9 -> "app-cancelled-all"
        10 -> "listener-cancelled"
        11 -> "listener-cancelled-all"
        12 -> "group-summary-cancelled"
        13 -> "group-optimization"
        14 -> "package-suspended"
        15 -> "profile-off"
        16 -> "unautobundled"
        17 -> "channel-banned"
        18 -> "snoozed"
        19 -> "timeout"
        20 -> "channel-removed"
        21 -> "clear-data"
        22 -> "assistant-cancelled"
        23 -> "lockdown"
        else -> "reason-$reason"
    }
}
