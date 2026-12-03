package mby.selfpush.core.crypto

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/*
 * Two-phone pairing, specified in tasks/t7-e2ee.md ("Pairing protocol").
 *
 * 1. The initiator (A) picks the other phone (B) from the server's roster and
 *    shows an offer QR: its public keys, a nonce, an expiry, a random
 *    challenge encrypted to B's roster key, and a signature over all of it
 *    and the B keys it expects.
 * 2. B scans the offer, checks it, decrypts A's challenge, and shows a reply
 *    QR: its own challenge encrypted to A, a hash proving it read A's
 *    challenge, and a signature over the full transcript.
 * 3. A scans the reply and checks the signature, the proof, and B's challenge.
 * 4. Both phones show six words derived from the transcript and both
 *    challenges. Only phones that hold their private keys can derive them, so
 *    matching words prove both phones took part. The user confirms on each
 *    phone before it pins the other's keys.
 */

/** This device, as pairing needs it. */
class PairingIdentity(
    val serverInstanceId: String,
    val username: String,
    val deviceId: String,
    val keys: DeviceKeys,
)

/** The other phone's device ID and the keys it proved it holds. */
data class PairedPeer(val deviceId: String, val keys: PublicKeys)

enum class PairingFailure {
    /** The scanned QR is not a Selfpush pairing code, or is damaged. */
    NOT_A_PAIRING_CODE,

    /** An offer was scanned where a reply was expected, or the reverse. */
    WRONG_STEP,

    /** The code comes from another Selfpush server or an earlier server data set. */
    WRONG_SERVER,
    WRONG_ACCOUNT,

    /** The code was made for another phone, or for this one. */
    NOT_FOR_THIS_DEVICE,

    /** The reply belongs to another offer. */
    WRONG_OFFER,
    EXPIRED,

    /** The server doesn't list the other phone as active with keys. */
    UNKNOWN_DEVICE,

    /** The keys in the code differ from the keys the server lists for that phone. */
    KEYS_DIFFER,

    /** A signature, challenge, or proof did not check out. */
    INVALID,

    /** This offer already finished or failed. */
    ALREADY_USED,
}

sealed interface PairingResult<out T> {
    data class Success<T>(val value: T) : PairingResult<T>

    data class Failure(val reason: PairingFailure) : PairingResult<Nothing>
}

/** The initiator's half. Keep it in memory only; it holds the challenge. */
class PendingOffer internal constructor(
    internal val me: PairingIdentity,
    val peerDeviceId: String,
    internal val peerKeys: PublicKeys,
    internal val nonce: ByteArray,
    internal val expiresAt: Long,
    internal val challenge: ByteArray,
    internal val challengeHash: ByteArray,
    val qrText: String,
) {
    internal val used = AtomicBoolean(false)

    override fun toString() = "PendingOffer(peer=$peerDeviceId)"
}

/** The responder's half: the reply QR to show and the words to compare. */
class PendingAnswer internal constructor(
    val qrText: String,
    val words: List<String>,
    val peer: PairedPeer,
)

/** The initiator's result: the words to compare and the peer to pin once they match. */
class CompletedPairing internal constructor(
    val words: List<String>,
    val peer: PairedPeer,
)

object Pairing {
    const val OFFER_LIFETIME_SECONDS = 300L

    /** How far the two phones' clocks may disagree. */
    const val CLOCK_SKEW_SECONDS = 120L

    const val WORD_COUNT = 6

    private const val QR_PREFIX = "SELFPUSH-PAIR:"
    private const val VERSION: Byte = 1
    private const val OFFER: Byte = 1
    private const val REPLY: Byte = 2
    private const val NONCE_SIZE = 32
    private const val CHALLENGE_SIZE = 32

    /** Starts pairing with [peerDeviceId], whose keys come from the server's roster. */
    fun offer(
        me: PairingIdentity,
        peerDeviceId: String,
        peerKeys: PublicKeys,
        nowSeconds: Long,
        random: SecureRandom = SecureRandom(),
    ): PendingOffer {
        require(peerDeviceId != me.deviceId) { "A phone can't pair with itself" }
        val nonce = random.bytes(NONCE_SIZE)
        val challenge = random.bytes(CHALLENGE_SIZE)
        val expiresAt = nowSeconds + OFFER_LIFETIME_SECONDS
        val sealed = DeviceCrypto.seal(
            peerKeys,
            EncryptionContext.PAIRING_CHALLENGE,
            offerChallengeContext(me, peerDeviceId, nonce, expiresAt),
            challenge,
        )
        val signed = offerSigned(me, me.keys.publicKeys, peerDeviceId, peerKeys, nonce, expiresAt, sha256(sealed))
        val signature = me.keys.sign(SignatureDomain.PAIRING_TRANSCRIPT, signed)
        val mine = me.keys.publicKeys
        val qr = qrText(
            OFFER,
            me.serverInstanceId.utf8(), me.username.utf8(), me.deviceId.utf8(),
            mine.encryption, mine.signing, peerDeviceId.utf8(), nonce, expiresAt.bytes(), sealed, signature,
        )
        return PendingOffer(me, peerDeviceId, peerKeys, nonce, expiresAt, challenge, sha256(sealed), qr)
    }

    /**
     * Answers an offer scanned on this phone. [rosterKeys] gives the keys the
     * server lists for an active device, or null when it lists none.
     */
    fun answer(
        me: PairingIdentity,
        scanned: String,
        rosterKeys: (deviceId: String) -> PublicKeys?,
        nowSeconds: Long,
        random: SecureRandom = SecureRandom(),
    ): PairingResult<PendingAnswer> {
        val fields = parse(scanned, OFFER) { return it }
        if (fields.size != 10) return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val instance = fields[0].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val username = fields[1].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val peerId = fields[2].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val peerKeys = publicKeys(fields[3], fields[4]) ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val toId = fields[5].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val nonce = fields[6].takeIf { it.size == NONCE_SIZE } ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val expiresAt = fields[7].long() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val sealed = fields[8]
        val signature = fields[9]

        if (instance != me.serverInstanceId) return failure(PairingFailure.WRONG_SERVER)
        if (username != me.username) return failure(PairingFailure.WRONG_ACCOUNT)
        if (toId != me.deviceId || peerId == me.deviceId) return failure(PairingFailure.NOT_FOR_THIS_DEVICE)
        if (nowSeconds > expiresAt + CLOCK_SKEW_SECONDS ||
            expiresAt - nowSeconds > OFFER_LIFETIME_SECONDS + CLOCK_SKEW_SECONDS
        ) {
            return failure(PairingFailure.EXPIRED)
        }
        val listed = rosterKeys(peerId) ?: return failure(PairingFailure.UNKNOWN_DEVICE)
        if (listed != peerKeys) return failure(PairingFailure.KEYS_DIFFER)

        val mine = me.keys.publicKeys
        // Fails too when the offer was made for other keys than this phone's.
        val signed = offerSigned(me, peerKeys, me.deviceId, mine, nonce, expiresAt, sha256(sealed), initiatorId = peerId)
        if (!DeviceCrypto.verify(peerKeys, SignatureDomain.PAIRING_TRANSCRIPT, signed, signature)) {
            return failure(PairingFailure.INVALID)
        }
        val peerChallenge = try {
            me.keys.open(EncryptionContext.PAIRING_CHALLENGE, offerChallengeContext(me, me.deviceId, nonce, expiresAt, peerId), sealed)
        } catch (_: GeneralSecurityException) {
            return failure(PairingFailure.INVALID)
        }
        if (peerChallenge.size != CHALLENGE_SIZE) return failure(PairingFailure.INVALID)

        val myNonce = random.bytes(NONCE_SIZE)
        val myChallenge = random.bytes(CHALLENGE_SIZE)
        val mySealed = DeviceCrypto.seal(
            peerKeys,
            EncryptionContext.PAIRING_CHALLENGE,
            replyChallengeContext(me, initiatorId = peerId, responderId = me.deviceId, nonce, myNonce),
            myChallenge,
        )
        val transcript = transcript(
            me, peerId, peerKeys, me.deviceId, mine, nonce, myNonce, expiresAt, sha256(sealed), sha256(mySealed),
        )
        val proof = proof(peerChallenge, transcript)
        val mySignature = me.keys.sign(SignatureDomain.PAIRING_TRANSCRIPT, transcript)
        val qr = qrText(
            REPLY,
            me.deviceId.utf8(), mine.encryption, mine.signing, peerId.utf8(), nonce, myNonce, mySealed, proof, mySignature,
        )
        val words = words(transcript, peerChallenge, myChallenge)
        return PairingResult.Success(PendingAnswer(qr, words, PairedPeer(peerId, peerKeys)))
    }

    /** Checks the reply scanned on the initiator. An offer finishes at most once. */
    fun finish(offer: PendingOffer, scanned: String, nowSeconds: Long): PairingResult<CompletedPairing> {
        val fields = parse(scanned, REPLY) { return it }
        if (fields.size != 9) return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val peerId = fields[0].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val peerKeys = publicKeys(fields[1], fields[2]) ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val toId = fields[3].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val nonce = fields[4]
        val peerNonce = fields[5].takeIf { it.size == NONCE_SIZE } ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val peerSealed = fields[6]
        val proof = fields[7]
        val signature = fields[8]

        val me = offer.me
        if (toId != me.deviceId) return failure(PairingFailure.NOT_FOR_THIS_DEVICE)
        if (!MessageDigest.isEqual(nonce, offer.nonce) || peerId != offer.peerDeviceId) {
            return failure(PairingFailure.WRONG_OFFER)
        }
        if (!offer.used.compareAndSet(false, true)) return failure(PairingFailure.ALREADY_USED)
        if (nowSeconds > offer.expiresAt) return failure(PairingFailure.EXPIRED)
        if (peerKeys != offer.peerKeys) return failure(PairingFailure.KEYS_DIFFER)

        val transcript = transcript(
            me, me.deviceId, me.keys.publicKeys, peerId, peerKeys,
            offer.nonce, peerNonce, offer.expiresAt, offer.challengeHash, sha256(peerSealed),
        )
        if (!DeviceCrypto.verify(peerKeys, SignatureDomain.PAIRING_TRANSCRIPT, transcript, signature)) {
            return failure(PairingFailure.INVALID)
        }
        if (!MessageDigest.isEqual(proof, proof(offer.challenge, transcript))) return failure(PairingFailure.INVALID)
        val peerChallenge = try {
            me.keys.open(
                EncryptionContext.PAIRING_CHALLENGE,
                replyChallengeContext(me, initiatorId = me.deviceId, responderId = peerId, offer.nonce, peerNonce),
                peerSealed,
            )
        } catch (_: GeneralSecurityException) {
            return failure(PairingFailure.INVALID)
        }
        if (peerChallenge.size != CHALLENGE_SIZE) return failure(PairingFailure.INVALID)
        return PairingResult.Success(CompletedPairing(words(transcript, offer.challenge, peerChallenge), PairedPeer(peerId, peerKeys)))
    }

    /** True when [scanned] looks like an offer rather than a reply, before any checks. */
    fun isOffer(scanned: String): Boolean = kind(scanned) == OFFER

    private fun offerSigned(
        me: PairingIdentity,
        initiatorKeys: PublicKeys,
        responderId: String,
        responderKeys: PublicKeys,
        nonce: ByteArray,
        expiresAt: Long,
        sealedHash: ByteArray,
        initiatorId: String = me.deviceId,
    ) = fields(
        "selfpush/e2ee/v1/pairing/offer".utf8(),
        me.serverInstanceId.utf8(), me.username.utf8(),
        initiatorId.utf8(), initiatorKeys.encryption, initiatorKeys.signing,
        responderId.utf8(), responderKeys.encryption, responderKeys.signing,
        nonce, expiresAt.bytes(), sealedHash,
    )

    private fun offerChallengeContext(
        me: PairingIdentity,
        responderId: String,
        nonce: ByteArray,
        expiresAt: Long,
        initiatorId: String = me.deviceId,
    ) = fields(
        "selfpush/e2ee/v1/pairing/offer-challenge".utf8(),
        me.serverInstanceId.utf8(), me.username.utf8(), initiatorId.utf8(), responderId.utf8(), nonce, expiresAt.bytes(),
    )

    private fun replyChallengeContext(
        me: PairingIdentity,
        initiatorId: String,
        responderId: String,
        nonce: ByteArray,
        responderNonce: ByteArray,
    ) = fields(
        "selfpush/e2ee/v1/pairing/reply-challenge".utf8(),
        me.serverInstanceId.utf8(), me.username.utf8(), initiatorId.utf8(), responderId.utf8(), nonce, responderNonce,
    )

    /** Everything both phones agreed on; the responder signs it and both derive the words from it. */
    private fun transcript(
        me: PairingIdentity,
        initiatorId: String,
        initiatorKeys: PublicKeys,
        responderId: String,
        responderKeys: PublicKeys,
        nonce: ByteArray,
        responderNonce: ByteArray,
        expiresAt: Long,
        offerSealedHash: ByteArray,
        replySealedHash: ByteArray,
    ) = fields(
        "selfpush/e2ee/v1/pairing/transcript".utf8(),
        me.serverInstanceId.utf8(), me.username.utf8(),
        initiatorId.utf8(), initiatorKeys.encryption, initiatorKeys.signing,
        responderId.utf8(), responderKeys.encryption, responderKeys.signing,
        nonce, responderNonce, expiresAt.bytes(), offerSealedHash, replySealedHash,
    )

    /** The responder's proof that it read the challenge: a hash, never the challenge itself. */
    private fun proof(challenge: ByteArray, transcript: ByteArray) =
        sha256(fields("selfpush/e2ee/v1/pairing/response".utf8(), challenge, transcript))

    internal fun words(transcript: ByteArray, offerChallenge: ByteArray, replyChallenge: ByteArray): List<String> {
        var value = BigInteger(1, sha256(fields("selfpush/e2ee/v1/pairing/words".utf8(), transcript, offerChallenge, replyChallenge)))
        val size = BigInteger.valueOf(pairingWords.size.toLong())
        return List(WORD_COUNT) {
            val (quotient, remainder) = value.divideAndRemainder(size)
            value = quotient
            pairingWords[remainder.toInt()]
        }
    }

    private fun qrText(kind: Byte, vararg values: ByteArray): String =
        QR_PREFIX + encoder.encodeToString(byteArrayOf(VERSION, kind) + fields(*values))

    private fun kind(scanned: String): Byte? {
        if (!scanned.startsWith(QR_PREFIX)) return null
        val bytes = try {
            decoder.decode(scanned.removePrefix(QR_PREFIX))
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.size < 2 || bytes[0] != VERSION) return null
        return bytes[1]
    }

    private inline fun parse(scanned: String, kind: Byte, fail: (PairingResult.Failure) -> Nothing): List<ByteArray> {
        val found = kind(scanned) ?: fail(PairingResult.Failure(PairingFailure.NOT_A_PAIRING_CODE))
        if (found != kind) {
            fail(PairingResult.Failure(if (found == OFFER || found == REPLY) PairingFailure.WRONG_STEP else PairingFailure.NOT_A_PAIRING_CODE))
        }
        val bytes = decoder.decode(scanned.removePrefix(QR_PREFIX))
        return readFields(bytes, 2) ?: fail(PairingResult.Failure(PairingFailure.NOT_A_PAIRING_CODE))
    }

    private fun failure(reason: PairingFailure) = PairingResult.Failure(reason)

    private fun publicKeys(encryption: ByteArray, signing: ByteArray): PublicKeys? =
        if (encryption.size != KEY_SIZE || signing.size != KEY_SIZE || encryption.contentEquals(signing)) null
        else PublicKeys(encryption, signing)

    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()
}

/** Each value as a 2-byte big-endian length, then its bytes. */
internal fun fields(vararg values: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    for (value in values) {
        require(value.size <= 0xFFFF) { "Field too long" }
        out.write(value.size ushr 8)
        out.write(value.size and 0xFF)
        out.write(value)
    }
    return out.toByteArray()
}

/** Reads [fields] output starting at [offset]; null unless it uses every byte exactly. */
internal fun readFields(bytes: ByteArray, offset: Int = 0): List<ByteArray>? {
    val out = mutableListOf<ByteArray>()
    var at = offset
    while (at < bytes.size) {
        if (at + 2 > bytes.size) return null
        val size = ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
        at += 2
        if (at + size > bytes.size) return null
        out += bytes.copyOfRange(at, at + size)
        at += size
    }
    return out
}

private fun SecureRandom.bytes(size: Int) = ByteArray(size).also(::nextBytes)

private fun sha256(value: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(value)

private fun String.utf8() = encodeToByteArray()

/** Strict UTF-8 that round-trips, without control characters; null otherwise. */
private fun ByteArray.text(): String? {
    val value = decodeToString()
    if (!value.encodeToByteArray().contentEquals(this) || value.isEmpty() || value.any { it.isISOControl() }) return null
    return value
}

private fun Long.bytes(): ByteArray = ByteBuffer.allocate(Long.SIZE_BYTES).putLong(this).array()

private fun ByteArray.long(): Long? = if (size == Long.SIZE_BYTES) ByteBuffer.wrap(this).long else null
