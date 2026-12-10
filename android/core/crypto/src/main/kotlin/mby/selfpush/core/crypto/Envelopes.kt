package mby.selfpush.core.crypto

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom

/*
 * Encrypted envelopes; protocol decisions are in docs/adr/0001-e2ee-for-every-account.md.
 *
 * The sender encrypts one payload separately to each recipient with HPKE and
 * signs each envelope with its signing key. The routing fields (server,
 * account, both device IDs, both key IDs, message ID and times) are bound
 * both as HPKE info and under the signature, so an envelope can't be moved
 * to another recipient, sender, message or time. The server stores and
 * relays the bytes without reading them.
 */

/** What a decrypted envelope carries. [type] says how to read [body]; the server never sees it. */
class Payload(val type: String, val body: ByteArray) {
    init {
        require(type.isNotEmpty() && type.length <= 64 && type.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) {
            "Payload types are short lowercase words"
        }
    }
}

/** An envelope that checked out: who sent it, its message ID, and what it carried. */
class OpenedEnvelope internal constructor(
    val senderId: String,
    val messageId: ByteArray,
    val issuedAt: Long,
    val expiresAt: Long,
    val payload: Payload,
)

enum class EnvelopeFailure {
    /** Not an envelope of a version this app reads, or damaged. */
    MALFORMED,

    /** Made for another server, account, device or key, or the server named another sender or message. */
    NOT_FOR_THIS_DEVICE,

    /** The sender isn't a device this one accepted, or its key changed. */
    UNKNOWN_SENDER,

    /** Past its expiry, or dated too far ahead of this device's clock. */
    EXPIRED,

    /** The signature or the encryption didn't check out: the envelope was changed. */
    INVALID,
}

sealed interface EnvelopeResult {
    class Opened(val envelope: OpenedEnvelope) : EnvelopeResult

    data class Failed(val reason: EnvelopeFailure) : EnvelopeResult
}

object Envelopes {
    const val MESSAGE_ID_SIZE = 16

    /** Longest plaintext body; the server's envelope limit leaves room for the rest. */
    const val MAX_BODY_SIZE = 16 * 1024

    /** How far the sender's and this device's clocks may disagree. */
    const val CLOCK_SKEW_SECONDS = 120L

    private const val VERSION: Byte = 1

    fun newMessageId(random: SecureRandom = SecureRandom()): ByteArray = ByteArray(MESSAGE_ID_SIZE).also(random::nextBytes)

    /** One envelope from [me] to [recipient]; the same [messageId] goes to every recipient of one send. */
    fun seal(
        me: PairingIdentity,
        recipient: PairedPeer,
        messageId: ByteArray,
        issuedAt: Long,
        expiresAt: Long,
        payload: Payload,
    ): ByteArray {
        require(messageId.size == MESSAGE_ID_SIZE) { "Message IDs are $MESSAGE_ID_SIZE bytes" }
        require(payload.body.size <= MAX_BODY_SIZE) { "Payload too large" }
        require(expiresAt > issuedAt) { "An envelope must expire after it is issued" }
        require(recipient.deviceId != me.deviceId) { "A device can't send to itself" }
        val header = Header(
            me.serverInstanceId, me.username,
            me.deviceId, sha256(me.keys.publicKeys.signing),
            recipient.deviceId, sha256(recipient.keys.encryption),
            messageId, issuedAt, expiresAt,
        )
        val ciphertext = DeviceCrypto.seal(
            recipient.keys,
            EncryptionContext.MESSAGE_PAYLOAD,
            header.fields(),
            fields(payload.type.encodeToByteArray(), payload.body),
        )
        val signature = me.keys.sign(SignatureDomain.MESSAGE_ENVELOPE, signed(header, ciphertext))
        return byteArrayOf(VERSION) + fields(*header.values(), ciphertext, signature)
    }

    /**
     * Checks and opens an envelope the server listed as sent by [from] with
     * [messageId]. [acceptedKeys] gives the keys this device accepted for an
     * active device, or null.
     */
    fun open(
        me: PairingIdentity,
        from: String,
        messageId: ByteArray,
        envelope: ByteArray,
        acceptedKeys: (deviceId: String) -> PublicKeys?,
        nowSeconds: Long,
    ): EnvelopeResult {
        if (envelope.isEmpty() || envelope[0] != VERSION) return failed(EnvelopeFailure.MALFORMED)
        val parts = readFields(envelope, 1)
        if (parts == null || parts.size != 11) return failed(EnvelopeFailure.MALFORMED)
        val header = Header(
            parts[0].text() ?: return failed(EnvelopeFailure.MALFORMED),
            parts[1].text() ?: return failed(EnvelopeFailure.MALFORMED),
            parts[2].text() ?: return failed(EnvelopeFailure.MALFORMED),
            parts[3],
            parts[4].text() ?: return failed(EnvelopeFailure.MALFORMED),
            parts[5],
            parts[6],
            parts[7].long() ?: return failed(EnvelopeFailure.MALFORMED),
            parts[8].long() ?: return failed(EnvelopeFailure.MALFORMED),
        )
        val ciphertext = parts[9]
        val signature = parts[10]
        if (header.messageId.size != MESSAGE_ID_SIZE) return failed(EnvelopeFailure.MALFORMED)

        val mine = me.keys.publicKeys
        if (header.serverInstanceId != me.serverInstanceId ||
            header.username != me.username ||
            header.recipientId != me.deviceId ||
            !MessageDigest.isEqual(header.recipientKeyId, sha256(mine.encryption)) ||
            header.senderId != from ||
            header.senderId == me.deviceId ||
            !MessageDigest.isEqual(header.messageId, messageId)
        ) {
            return failed(EnvelopeFailure.NOT_FOR_THIS_DEVICE)
        }
        val senderKeys = acceptedKeys(header.senderId) ?: return failed(EnvelopeFailure.UNKNOWN_SENDER)
        if (!MessageDigest.isEqual(header.senderKeyId, sha256(senderKeys.signing))) {
            return failed(EnvelopeFailure.UNKNOWN_SENDER)
        }
        if (!DeviceCrypto.verify(senderKeys, SignatureDomain.MESSAGE_ENVELOPE, signed(header, ciphertext), signature)) {
            return failed(EnvelopeFailure.INVALID)
        }
        if (header.expiresAt <= header.issuedAt ||
            nowSeconds > header.expiresAt + CLOCK_SKEW_SECONDS ||
            header.issuedAt > nowSeconds + CLOCK_SKEW_SECONDS
        ) {
            return failed(EnvelopeFailure.EXPIRED)
        }
        val plaintext = try {
            me.keys.open(EncryptionContext.MESSAGE_PAYLOAD, header.fields(), ciphertext)
        } catch (_: GeneralSecurityException) {
            return failed(EnvelopeFailure.INVALID)
        }
        val inner = readFields(plaintext)
        if (inner == null || inner.size != 2 || inner[1].size > MAX_BODY_SIZE) return failed(EnvelopeFailure.INVALID)
        val payload = try {
            Payload(inner[0].text() ?: return failed(EnvelopeFailure.INVALID), inner[1])
        } catch (_: IllegalArgumentException) {
            return failed(EnvelopeFailure.INVALID)
        }
        return EnvelopeResult.Opened(
            OpenedEnvelope(header.senderId, header.messageId, header.issuedAt, header.expiresAt, payload),
        )
    }

    private class Header(
        val serverInstanceId: String,
        val username: String,
        val senderId: String,
        val senderKeyId: ByteArray,
        val recipientId: String,
        val recipientKeyId: ByteArray,
        val messageId: ByteArray,
        val issuedAt: Long,
        val expiresAt: Long,
    ) {
        fun values() = arrayOf(
            serverInstanceId.encodeToByteArray(), username.encodeToByteArray(),
            senderId.encodeToByteArray(), senderKeyId,
            recipientId.encodeToByteArray(), recipientKeyId,
            messageId, issuedAt.bytes(), expiresAt.bytes(),
        )

        fun fields() = fields(*values())
    }

    private fun signed(header: Header, ciphertext: ByteArray) =
        fields("selfpush/e2ee/v1/envelope".encodeToByteArray(), header.fields(), ciphertext)

    private fun failed(reason: EnvelopeFailure) = EnvelopeResult.Failed(reason)
}

private fun sha256(value: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(value)

private fun Long.bytes(): ByteArray = ByteBuffer.allocate(Long.SIZE_BYTES).putLong(this).array()

private fun ByteArray.long(): Long? = if (size == Long.SIZE_BYTES) ByteBuffer.wrap(this).long else null

/** Strict UTF-8 that round-trips, without control characters; null otherwise. */
private fun ByteArray.text(): String? {
    val value = decodeToString()
    if (!value.encodeToByteArray().contentEquals(this) || value.isEmpty() || value.any { it.isISOControl() }) return null
    return value
}
