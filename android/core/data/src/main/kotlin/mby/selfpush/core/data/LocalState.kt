package mby.selfpush.core.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mby.selfpush.core.model.EncryptionStatus
import mby.selfpush.core.model.SignOutReason
import mby.selfpush.core.network.DeviceSettingsReport

/** Everything the app keeps between runs, in one DataStore file. */
@Serializable
internal data class LocalState(
    val session: StoredSession? = null,
    val signOutReason: SignOutReason? = null,
    val accountDisabled: Boolean = false,
    val push: StoredPush = StoredPush(),
    /** The color of each other device, as last read from the server or chosen here. */
    val shareTargetColors: Map<String, String> = emptyMap(),
    /** Devices whose color was chosen here and hasn't reached the server yet. */
    val unsentShareTargetColors: Set<String> = emptySet(),
    /** SHA-256 of the last enrollment key that worked, so a replayed link doesn't refill a spent key. */
    val usedKeyHash: String? = null,
    /** This enrollment's end-to-end encryption keys; cleared with the session. */
    val crypto: StoredCrypto? = null,
    /** Set when the keys can't be made or used; cleared with the session. */
    val cryptoProblem: EncryptionStatus? = null,
    /** Phones paired with this one; their keys are pinned. Cleared with the session. */
    val pairedDevices: List<StoredPeer> = emptyList(),
    /** Decrypted test messages, newest first. Cleared with the session, also when signed out by the server. */
    val receivedMessages: List<StoredMessage> = emptyList(),
    /** Envelopes already stored here, kept until they could no longer arrive, so a repeat shows nothing twice. */
    val seenEnvelopes: List<SeenEnvelope> = emptyList(),
    /** Envelopes that failed their checks and were discarded. */
    val rejectedEnvelopes: Int = 0,
    /** Notification mirroring settings, queue and receive order. Cleared with the session. */
    val mirror: StoredMirror = StoredMirror(),
    /** SMS sharing (T12). Cleared with the session. */
    val sms: StoredSms = StoredSms(),
    /** Received files saved to Downloads, by file ID, so their screens can open them later. */
    val downloads: Map<String, SavedDownload> = emptyMap(),
    /** The settings the server last accepted from this device; cleared with the session. */
    val reportedSettings: DeviceSettingsReport? = null,
    val theme: ThemeMode = ThemeMode.SYSTEM,
)

@Serializable
internal data class StoredMessage(
    val senderId: String,
    val senderName: String,
    val text: String,
    val receivedAtMillis: Long,
)

@Serializable
internal data class SeenEnvelope(val senderId: String, val messageId: String, val keepUntilSeconds: Long)

@Serializable
internal data class StoredPeer(
    val deviceId: String,
    /** The name the server listed when pairing; a label only. */
    val name: String,
    val encryptionPublicKey: String,
    val signingPublicKey: String,
    val pairedAtMillis: Long,
    /** Set when another paired device vouched for this one instead of a direct pairing. */
    val vouchedBy: String? = null,
    val vouchedByName: String? = null,
)

@Serializable
internal data class StoredCrypto(
    /** The enrollment the keys belong to. */
    val deviceId: String,
    /** [mby.selfpush.core.crypto.DeviceKeys.encode] output, sealed by [KeyCipher]. */
    val sealedKeys: String,
    val encryptionPublicKey: String,
    val signingPublicKey: String,
    /** True once the server accepted the public keys. */
    val registered: Boolean = false,
)

@Serializable
internal data class StoredSession(
    val server: String,
    val deviceId: String,
    val deviceName: String,
    val username: String,
    /** The device credential, sealed by [TokenCipher]. */
    val sealedToken: String,
    /** Whether the server keeps push titles, as it last said. */
    val pushTitles: Boolean = true,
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

/** Where a received file was saved, and the type to open it as. */
@Serializable
internal data class SavedDownload(val uri: String, val mediaType: String)
