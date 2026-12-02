package mby.selfpush.core.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mby.selfpush.core.model.SignOutReason

/** Everything the app keeps between runs, in one DataStore file. */
@Serializable
internal data class LocalState(
    val session: StoredSession? = null,
    val signOutReason: SignOutReason? = null,
    val accountDisabled: Boolean = false,
    val push: StoredPush = StoredPush(),
    val shareTargetColors: Map<String, String> = emptyMap(),
    /** SHA-256 of the last enrollment key that worked, so a replayed link doesn't refill a spent key. */
    val usedKeyHash: String? = null,
)

@Serializable
internal data class StoredSession(
    val server: String,
    val deviceId: String,
    val deviceName: String,
    val username: String,
    /** The device credential, sealed by [TokenCipher]. */
    val sealedToken: String,
)

@Serializable
internal data class StoredPush(
    /** The endpoint the distributor gave us, or null when there is none. */
    val endpoint: String? = null,
    /** The endpoint the server has confirmed, or null when the server has none. */
    val serverEndpoint: String? = null,
    val lastHintAtMillis: Long? = null,
    val distributorFailure: String? = null,
    val endpointRejected: String? = null,
)

internal object LocalStateSerializer : Serializer<LocalState> {
    private val json = Json { ignoreUnknownKeys = true }

    override val defaultValue = LocalState()

    override suspend fun readFrom(input: InputStream): LocalState = try {
        json.decodeFromString(LocalState.serializer(), input.readBytes().decodeToString())
    } catch (e: SerializationException) {
        throw CorruptionException("Unreadable app state", e)
    } catch (e: IllegalArgumentException) {
        throw CorruptionException("Unreadable app state", e)
    }

    override suspend fun writeTo(t: LocalState, output: OutputStream) {
        output.write(json.encodeToString(LocalState.serializer(), t).encodeToByteArray())
    }
}
