package mby.selfpush.core.network

import kotlinx.serialization.SerialName
import mby.selfpush.core.model.InboxPush
import kotlinx.serialization.Serializable

/** The device credential and where it is valid. */
data class DeviceCredential(val server: String, val deviceId: String, val token: String) {
    override fun toString() = "DeviceCredential(server=$server, deviceId=$deviceId, token=<redacted>)"
}

data class Enrolled(val credential: DeviceCredential, val deviceName: String, val username: String)

data class Me(
    val username: String,
    val isAdmin: Boolean,
    val deviceName: String,
    val pushRegistered: Boolean,
    /** False when the server is set to leave titles off pushes. */
    val pushTitles: Boolean = true,
)

/** A page of the push list, newest first. [cursor] is where the event feed continues from. */
data class PushPage(val pushes: List<InboxPush>, val cursor: Long, val hasMore: Boolean)

/** A page of the event feed. [pushes] holds each changed push's current state, oldest event first. */
/** One page of the event feed: pushes to store and the IDs of pushes deleted for every device. */
data class EventPage(
    val pushes: List<InboxPush>,
    val cursor: Long,
    val hasMore: Boolean,
    val deleted: List<String> = emptyList(),
)

@Serializable
internal data class ExchangeRequest(val key: String, val name: String)

@Serializable
internal data class PushEndpointRequest(val endpoint: String)

@Serializable
internal data class DeviceColorRequest(val color: String)

@Serializable
internal data class WaitingResponse(val pushes: Int)

@Serializable
internal data class DeletedResponse(val deleted: Int)

/** What the website shows of a device's mirroring and SMS choices. */
@Serializable
data class DeviceSettingsReport(
    val mirror: Boolean,
    @SerialName("mirror_apps") val mirrorApps: Int,
    @SerialName("receive_mirrored") val receiveMirrored: Boolean,
    @SerialName("share_sms") val shareSms: Boolean,
)

/**
 * The server's list of the account's active devices and their public keys.
 * It is a lookup hint, never proof of identity; pairing proves the keys.
 */
data class CryptoRoster(val serverInstanceId: String, val devices: List<RosterDevice>)

/**
 * Keys are unpadded base64url as the server sent them; null until the device
 * registered keys. [vouches] are other devices' signed statements about these
 * keys, unchecked: only devices that accepted the voucher can check them.
 */
data class RosterDevice(
    val id: String,
    val name: String,
    val encryptionPublicKey: String?,
    val signingPublicKey: String?,
    val vouches: List<RosterVouch> = emptyList(),
) {
    val cryptoReady: Boolean get() = encryptionPublicKey != null && signingPublicKey != null
}

/** [by]'s vouch: a signature, unpadded base64url. */
data class RosterVouch(val by: String, val signature: String)

/** A pairing message another device of the account sent to this one. */
class PairingMessage(val from: String, val body: ByteArray)

/** An encrypted envelope waiting for this device; [body] is opaque to the server. */
class WaitingEnvelope(val id: Long, val from: String, val messageId: ByteArray, val expiresAt: Long, val body: ByteArray)

@Serializable
internal data class EnvelopeItemJson(val to: String, val body: String)

@Serializable
internal data class EnvelopeSendRequest(
    @SerialName("message_id") val messageId: String,
    @SerialName("expires_at") val expiresAt: Long,
    val envelopes: List<EnvelopeItemJson>,
)

@Serializable
internal data class EnvelopeJson(
    val id: Long,
    val from: String,
    @SerialName("message_id") val messageId: String,
    @SerialName("expires_at") val expiresAt: Long,
    val body: String,
)

@Serializable
internal data class EnvelopesResponse(val envelopes: List<EnvelopeJson>)

@Serializable
internal data class VouchJson(val by: String, val signature: String)

@Serializable
internal data class VouchRequest(val signature: String)

@Serializable
internal data class PairingMessageRequest(val to: String, val body: String)

@Serializable
internal data class PairingMessageJson(val from: String, val body: String)

@Serializable
internal data class PairingMessagesResponse(val messages: List<PairingMessageJson>)

@Serializable
internal data class CryptoRosterResponse(
    @SerialName("server_instance_id") val serverInstanceId: String,
    val devices: List<CryptoDeviceJson>,
)

@Serializable
internal data class CryptoDeviceJson(
    val id: String,
    val name: String,
    @SerialName("crypto_ready") val cryptoReady: Boolean = false,
    @SerialName("encryption_public_key") val encryptionPublicKey: String? = null,
    @SerialName("signing_public_key") val signingPublicKey: String? = null,
    val vouches: List<VouchJson> = emptyList(),
)

@Serializable
internal data class CryptoKeysRequest(
    @SerialName("encryption_public_key") val encryptionPublicKey: String,
    @SerialName("signing_public_key") val signingPublicKey: String,
)

@Serializable
internal data class DeviceJson(
    val id: String,
    val name: String,
    @SerialName("push_registered") val pushRegistered: Boolean = false,
    val color: String? = null,
    val current: Boolean = false,
)

@Serializable
internal data class DevicesResponse(val devices: List<DeviceJson>)

/** Exactly one of [deviceIds] and [allDevices] is set; nulls are left out of the JSON. */
@Serializable
internal data class CreatePushRequest(
    val type: String,
    val title: String,
    val body: String,
    val url: String?,
    @SerialName("device_ids") val deviceIds: List<String>?,
    @SerialName("all_devices") val allDevices: Boolean?,
    @SerialName("upload_id") val uploadId: String? = null,
)

/** Where an upload is on the server: reserved, then uploaded, complete once checked, attached once sent. */
enum class UploadState { RESERVED, UPLOADED, COMPLETE, ATTACHED, EXPIRED }

data class Upload(val id: String, val state: UploadState)

@Serializable
internal data class ReserveUploadRequest(
    @SerialName("file_name") val fileName: String,
    @SerialName("media_type") val mediaType: String,
    val size: Long,
)

@Serializable
internal data class CompleteUploadRequest(val sha256: String)

@Serializable
internal data class UploadJson(val id: String, val state: String)

@Serializable
internal data class FileJson(
    val id: String,
    val name: String = "",
    @SerialName("media_type") val mediaType: String = "",
    val size: Long = 0,
    val sha256: String = "",
    @SerialName("expires_at") val expiresAt: String,
    val expired: Boolean = false,
)

@Serializable
internal data class ExchangeResponse(
    val device: DeviceJson,
    val username: String,
    val token: String,
    @SerialName("token_type") val tokenType: String,
)

@Serializable
internal data class MeResponse(
    val username: String,
    @SerialName("is_admin") val isAdmin: Boolean = false,
    val device: DeviceJson? = null,
    /** Older servers leave it out; they always keep titles. */
    @SerialName("push_titles") val pushTitles: Boolean = true,
)

@Serializable
internal data class ErrorResponse(val error: ErrorBody)

@Serializable
internal data class ErrorBody(val code: String, val message: String = "")

@Serializable
internal data class PushJson(
    val id: String,
    val type: String,
    val title: String = "",
    val body: String = "",
    val url: String? = null,
    @SerialName("created_at") val createdAt: String,
    val sender: SenderJson,
    val recipients: List<RecipientJson> = emptyList(),
    val file: FileJson? = null,
)

@Serializable
internal data class SenderJson(
    val kind: String,
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("device_name") val deviceName: String? = null,
    /** The automation token's name, for kind "automation". */
    val name: String? = null,
)

@Serializable
internal data class RecipientJson(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String = "",
    val state: String,
    val attempts: Int = 0,
    @SerialName("sent_at") val sentAt: String? = null,
    @SerialName("fetched_at") val fetchedAt: String? = null,
    @SerialName("last_error") val lastError: String? = null,
)

@Serializable
internal data class PushListResponse(
    val pushes: List<PushJson>,
    val cursor: Long,
    @SerialName("has_more") val hasMore: Boolean = false,
)

@Serializable
internal data class EventJson(val seq: Long, val type: String = "", val push: PushJson)

@Serializable
internal data class EventsResponse(
    val events: List<EventJson>,
    val cursor: Long,
    @SerialName("has_more") val hasMore: Boolean = false,
)