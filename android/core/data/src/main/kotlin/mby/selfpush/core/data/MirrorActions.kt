package mby.selfpush.core.data

import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** The envelope payload type for a command to a sending phone. */
internal const val ACTION_TYPE = "notification-action"

/** The envelope payload type for that phone's answer. */
internal const val RESULT_TYPE = "notification-result"

/** A command that takes longer than this to reach the sending phone is refused. */
internal const val ACTION_LIFETIME_SECONDS = 15L * 60

/** How a command on a mirrored notification went. */
@Serializable
enum class ActionOutcome {
    /** Done on the sending phone. */
    DONE,

    /** The notification, or that button, is gone there. */
    GONE,

    /** The sending phone doesn't let other phones act on its notifications. */
    NOT_ALLOWED,

    /** It reached the sending phone too late. */
    EXPIRED,

    /** The button opens a screen, which Android doesn't allow from the background. */
    UNSUPPORTED,

    FAILED,

    /** The sending phone stopped while running it; it may or may not have happened. */
    UNKNOWN,
}

/** Runs commands on this phone's notifications. Implemented by the app's listener. */
interface ActionExecutor {
    suspend fun dismiss(itemId: String): ActionOutcome

    /** Uses button [index], which must still be titled [title]; [text] answers a reply field. */
    suspend fun invoke(itemId: String, index: Int, title: String, text: String?): ActionOutcome
}

/** Dismiss when [action] is null, otherwise the button at that index. [sentAt] is in milliseconds. */
@Serializable
internal data class ActionCommand(
    val v: Int = 1,
    val id: String,
    val item: String,
    val action: Int? = null,
    val title: String? = null,
    val text: String? = null,
    val sentAt: Long,
)

@Serializable
internal data class ActionResult(val v: Int = 1, val command: String, val item: String, val outcome: ActionOutcome)

/** A payload waiting to be sent to device [to], or to every paired device when it is null; [body] is its JSON. */
@Serializable
internal data class Outgoing(val to: String?, val type: String, val body: String, val expiresAt: Long)

/** A command this phone took on; [outcome] stays null while it runs. */
@Serializable
internal data class HandledCommand(val from: String, val item: String, val outcome: ActionOutcome? = null, val atSeconds: Long)

internal object MirrorActions {
    /** A command still running after this long was interrupted. */
    const val RUNNING_SECONDS = 60L

    /** Commands are remembered well past their lifetime, so a late repeat still finds its record. */
    const val REMEMBER_SECONDS = 4 * ACTION_LIFETIME_SECONDS

    const val CLOCK_SKEW_MILLIS = 5L * 60 * 1000

    private val random = SecureRandom()

    fun newId(): String = ByteArray(16).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    fun encode(command: ActionCommand): String = Mirror.json.encodeToString(ActionCommand.serializer(), command)

    fun encode(result: ActionResult): String = Mirror.json.encodeToString(ActionResult.serializer(), result)

    fun decodeCommand(body: ByteArray): ActionCommand? = decode(ActionCommand.serializer(), body)?.takeIf { it.v == 1 }

    fun decodeResult(body: ByteArray): ActionResult? = decode(ActionResult.serializer(), body)?.takeIf { it.v == 1 }

    /** Forgets finished commands after a while; a running one stays until it is finished as unknown. */
    fun prune(handled: Map<String, HandledCommand>, nowSeconds: Long) =
        handled.filterValues { it.outcome == null || it.atSeconds >= nowSeconds - REMEMBER_SECONDS }

    private fun <T> decode(serializer: KSerializer<T>, body: ByteArray): T? = try {
        Mirror.json.decodeFromString(serializer, body.decodeToString())
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** The id a mirrored notification travels under, from its key on the sending phone. */
fun mirrorId(key: String): String = Mirror.id(key)
