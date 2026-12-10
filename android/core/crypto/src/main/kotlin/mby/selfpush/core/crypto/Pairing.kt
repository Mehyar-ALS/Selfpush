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
 * One-scan pairing; protocol decisions are in docs/adr/0001-e2ee-for-every-account.md
 * and docs/adr/0002-vouching-for-paired-devices.md.
 *
 * 1. The showing device (D) shows a code: its keys, a nonce and an expiry.
 * 2. The scanning device (S) scans it, checks D's keys against the server's
 *    roster, and sends D a hello through the server: its own keys, a random
 *    challenge encrypted to D, and a signature.
 * 3. D checks the hello, decrypts S's challenge, and answers through the
 *    server: its own challenge encrypted to S, a hash proving it read S's
 *    challenge, and a signature over the full transcript.
 * 4. S checks the answer and decrypts D's challenge. Both show six words
 *    derived from the transcript and both challenges. Only devices that hold
 *    their private keys can derive them, so matching words prove both took
 *    part and that the server relayed nothing of its own. The user confirms
 *    on each device before it accepts the other's keys.
 */

/** This device, as pairing needs it. */
class PairingIdentity(
    val serverInstanceId: String,
    val username: String,
    val deviceId: String,
    val keys: DeviceKeys,
)

/** The other device's ID and the keys it proved it holds. */
data class PairedPeer(val deviceId: String, val keys: PublicKeys)

enum class PairingFailure {
    /** The scanned QR is not a Selfpush pairing code, or a message is damaged. */
    NOT_A_PAIRING_CODE,

    /** A message of the wrong kind arrived. */
    WRONG_STEP,

    /** The code comes from another Selfpush server or an earlier server data set. */
    WRONG_SERVER,
    WRONG_ACCOUNT,

    /** The code is this device's own, or a message was meant for another device. */
    NOT_FOR_THIS_DEVICE,

    /** The message belongs to another code or scan. */
    WRONG_OFFER,
    EXPIRED,

    /** The server doesn't list the other device as active with keys. */
    UNKNOWN_DEVICE,

    /** The keys in the code or message differ from the keys the server lists. */
    KEYS_DIFFER,

    /** A signature, challenge, or proof did not check out. */
    INVALID,

    /** This code or scan already finished or failed. */
    ALREADY_USED,
}

sealed interface PairingResult<out T> {
    data class Success<T>(val value: T) : PairingResult<T>

    data class Failure(val reason: PairingFailure) : PairingResult<Nothing>
}

/** The showing device's code. Keep it in memory only; one hello can use it. */
class ShownCode internal constructor(
    internal val me: PairingIdentity,
    internal val nonce: ByteArray,
    val expiresAt: Long,
    val qrText: String,
) {
    internal val used = AtomicBoolean(false)

    override fun toString() = "ShownCode(expiresAt=$expiresAt)"
}

/** The scanning device's state: the hello to send to [peer] and the secret to check the answer. */
class ScannedCode internal constructor(
    internal val me: PairingIdentity,
    val peer: PairedPeer,
    internal val nonce: ByteArray,
    internal val myNonce: ByteArray,
    internal val expiresAt: Long,
    internal val challenge: ByteArray,
    internal val challengeHash: ByteArray,
    val hello: ByteArray,
) {
    internal val used = AtomicBoolean(false)

    override fun toString() = "ScannedCode(peer=${peer.deviceId})"
}

/** The showing device's result: the answer to send back, and the words to compare. */
class AnsweredHello internal constructor(
    val answer: ByteArray,
    val words: List<String>,
    val peer: PairedPeer,
)

/** The scanning device's result: the words to compare and the peer to accept once they match. */
class CompletedPairing internal constructor(
    val words: List<String>,
    val peer: PairedPeer,
)

object Pairing {
    const val CODE_LIFETIME_SECONDS = 300L

    /** How far the two devices' clocks may disagree. */
    const val CLOCK_SKEW_SECONDS = 120L

    const val WORD_COUNT = 6

    private const val QR_PREFIX = "SELFPUSH-PAIR:"
    private const val VERSION: Byte = 2
    private const val CODE: Byte = 1
    private const val HELLO: Byte = 2
    private const val ANSWER: Byte = 3
    private const val NONCE_SIZE = 32
    private const val CHALLENGE_SIZE = 32

    /** A new code for this device to show. */
    fun showCode(me: PairingIdentity, nowSeconds: Long, random: SecureRandom = SecureRandom()): ShownCode {
        val nonce = random.bytes(NONCE_SIZE)
        val expiresAt = nowSeconds + CODE_LIFETIME_SECONDS
        val mine = me.keys.publicKeys
        val qr = QR_PREFIX + encoder.encodeToString(
            message(
                CODE,
                me.serverInstanceId.utf8(), me.username.utf8(), me.deviceId.utf8(),
                mine.encryption, mine.signing, nonce, expiresAt.bytes(),
            ),
        )
        return ShownCode(me, nonce, expiresAt, qr)
    }

    /**
     * Reads a code scanned on this device. [rosterKeys] gives the keys the
     * server lists for an active device, or null when it lists none. On
     * success, send [ScannedCode.hello] to the peer.
     */
    fun scan(
        me: PairingIdentity,
        scanned: String,
        rosterKeys: (deviceId: String) -> PublicKeys?,
        nowSeconds: Long,
        random: SecureRandom = SecureRandom(),
    ): PairingResult<ScannedCode> {
        if (!scanned.startsWith(QR_PREFIX)) return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val bytes = try {
            decoder.decode(scanned.removePrefix(QR_PREFIX))
        } catch (_: IllegalArgumentException) {
            return failure(PairingFailure.NOT_A_PAIRING_CODE)
        }
        val fields = parse(bytes, CODE, 7) { return it }
        val instance = fields[0].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val username = fields[1].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val peerId = fields[2].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val peerKeys = publicKeys(fields[3], fields[4]) ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val nonce = fields[5].takeIf { it.size == NONCE_SIZE } ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val expiresAt = fields[6].long() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)

        if (instance != me.serverInstanceId) return failure(PairingFailure.WRONG_SERVER)
        if (username != me.username) return failure(PairingFailure.WRONG_ACCOUNT)
        if (peerId == me.deviceId) return failure(PairingFailure.NOT_FOR_THIS_DEVICE)
        if (nowSeconds > expiresAt + CLOCK_SKEW_SECONDS ||
            expiresAt - nowSeconds > CODE_LIFETIME_SECONDS + CLOCK_SKEW_SECONDS
        ) {
            return failure(PairingFailure.EXPIRED)
        }
        val listed = rosterKeys(peerId) ?: return failure(PairingFailure.UNKNOWN_DEVICE)
        if (listed != peerKeys) return failure(PairingFailure.KEYS_DIFFER)

        val ids = Ids(me, showerId = peerId, scannerId = me.deviceId)
        val myNonce = random.bytes(NONCE_SIZE)
        val challenge = random.bytes(CHALLENGE_SIZE)
        val sealed = DeviceCrypto.seal(
            peerKeys, EncryptionContext.PAIRING_CHALLENGE, ids.challengeContext("scanner", nonce, myNonce, expiresAt), challenge,
        )
        val mine = me.keys.publicKeys
        val signature = me.keys.sign(
            SignatureDomain.PAIRING_TRANSCRIPT,
            helloSigned(ids, peerKeys, mine, nonce, myNonce, expiresAt, sha256(sealed)),
        )
        val hello = message(
            HELLO,
            me.deviceId.utf8(), mine.encryption, mine.signing, peerId.utf8(), nonce, myNonce, sealed, signature,
        )
        return PairingResult.Success(
            ScannedCode(me, PairedPeer(peerId, peerKeys), nonce, myNonce, expiresAt, challenge, sha256(sealed), hello),
        )
    }

    /**
     * Answers a hello that [from] sent through the server for [code]. On
     * success, send [AnsweredHello.answer] back to [from]. A code accepts at
     * most one hello that matches it.
     */
    fun answer(
        code: ShownCode,
        from: String,
        hello: ByteArray,
        rosterKeys: (deviceId: String) -> PublicKeys?,
        nowSeconds: Long,
        random: SecureRandom = SecureRandom(),
    ): PairingResult<AnsweredHello> {
        val fields = parse(hello, HELLO, 8) { return it }
        val peerId = fields[0].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val peerKeys = publicKeys(fields[1], fields[2]) ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val toId = fields[3].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val nonce = fields[4]
        val peerNonce = fields[5].takeIf { it.size == NONCE_SIZE } ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val peerSealed = fields[6]
        val signature = fields[7]

        val me = code.me
        if (toId != me.deviceId || peerId != from || peerId == me.deviceId) return failure(PairingFailure.NOT_FOR_THIS_DEVICE)
        if (!MessageDigest.isEqual(nonce, code.nonce)) return failure(PairingFailure.WRONG_OFFER)
        if (!code.used.compareAndSet(false, true)) return failure(PairingFailure.ALREADY_USED)
        if (nowSeconds > code.expiresAt) return failure(PairingFailure.EXPIRED)
        val listed = rosterKeys(peerId) ?: return failure(PairingFailure.UNKNOWN_DEVICE)
        if (listed != peerKeys) return failure(PairingFailure.KEYS_DIFFER)

        val ids = Ids(me, showerId = me.deviceId, scannerId = peerId)
        val mine = me.keys.publicKeys
        val signed = helloSigned(ids, mine, peerKeys, code.nonce, peerNonce, code.expiresAt, sha256(peerSealed))
        if (!DeviceCrypto.verify(peerKeys, SignatureDomain.PAIRING_TRANSCRIPT, signed, signature)) {
            return failure(PairingFailure.INVALID)
        }
        val peerChallenge = try {
            me.keys.open(
                EncryptionContext.PAIRING_CHALLENGE,
                ids.challengeContext("scanner", code.nonce, peerNonce, code.expiresAt),
                peerSealed,
            )
        } catch (_: GeneralSecurityException) {
            return failure(PairingFailure.INVALID)
        }
        if (peerChallenge.size != CHALLENGE_SIZE) return failure(PairingFailure.INVALID)

        val challenge = random.bytes(CHALLENGE_SIZE)
        val sealed = DeviceCrypto.seal(
            peerKeys, EncryptionContext.PAIRING_CHALLENGE, ids.challengeContext("shower", code.nonce, peerNonce, code.expiresAt), challenge,
        )
        val transcript = transcript(ids, mine, peerKeys, code.nonce, peerNonce, code.expiresAt, sha256(peerSealed), sha256(sealed))
        val answer = message(
            ANSWER,
            me.deviceId.utf8(), peerId.utf8(), code.nonce, peerNonce, sealed,
            proof(peerChallenge, transcript), me.keys.sign(SignatureDomain.PAIRING_TRANSCRIPT, transcript),
        )
        return PairingResult.Success(
            AnsweredHello(answer, words(transcript, peerChallenge, challenge), PairedPeer(peerId, peerKeys)),
        )
    }

    /** Checks the answer [from] sent for [scan]. A scan finishes at most once. */
    fun finish(scan: ScannedCode, from: String, answer: ByteArray, nowSeconds: Long): PairingResult<CompletedPairing> {
        val fields = parse(answer, ANSWER, 7) { return it }
        val peerId = fields[0].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val toId = fields[1].text() ?: return failure(PairingFailure.NOT_A_PAIRING_CODE)
        val nonce = fields[2]
        val myNonce = fields[3]
        val peerSealed = fields[4]
        val proof = fields[5]
        val signature = fields[6]

        val me = scan.me
        if (toId != me.deviceId || peerId != from) return failure(PairingFailure.NOT_FOR_THIS_DEVICE)
        if (peerId != scan.peer.deviceId ||
            !MessageDigest.isEqual(nonce, scan.nonce) ||
            !MessageDigest.isEqual(myNonce, scan.myNonce)
        ) {
            return failure(PairingFailure.WRONG_OFFER)
        }
        if (!scan.used.compareAndSet(false, true)) return failure(PairingFailure.ALREADY_USED)
        if (nowSeconds > scan.expiresAt + CLOCK_SKEW_SECONDS) return failure(PairingFailure.EXPIRED)

        val ids = Ids(me, showerId = peerId, scannerId = me.deviceId)
        val peerKeys = scan.peer.keys
        val transcript = transcript(
            ids, peerKeys, me.keys.publicKeys, scan.nonce, scan.myNonce, scan.expiresAt, scan.challengeHash, sha256(peerSealed),
        )
        if (!DeviceCrypto.verify(peerKeys, SignatureDomain.PAIRING_TRANSCRIPT, transcript, signature)) {
            return failure(PairingFailure.INVALID)
        }
        if (!MessageDigest.isEqual(proof, proof(scan.challenge, transcript))) return failure(PairingFailure.INVALID)
        val peerChallenge = try {
            me.keys.open(
                EncryptionContext.PAIRING_CHALLENGE,
                ids.challengeContext("shower", scan.nonce, scan.myNonce, scan.expiresAt),
                peerSealed,
            )
        } catch (_: GeneralSecurityException) {
            return failure(PairingFailure.INVALID)
        }
        if (peerChallenge.size != CHALLENGE_SIZE) return failure(PairingFailure.INVALID)
        return PairingResult.Success(CompletedPairing(words(transcript, scan.challenge, peerChallenge), scan.peer))
    }

    /** True when [scanned] has the pairing code prefix, before any checks. */
    fun looksLikeCode(scanned: String): Boolean = scanned.startsWith(QR_PREFIX)

    /** The pairing participants, which every signed and sealed value names. */
    private class Ids(val me: PairingIdentity, val showerId: String, val scannerId: String) {
        fun challengeContext(sender: String, nonce: ByteArray, scannerNonce: ByteArray, expiresAt: Long) = fields(
            "selfpush/e2ee/v2/pairing/$sender-challenge".utf8(),
            me.serverInstanceId.utf8(), me.username.utf8(), showerId.utf8(), scannerId.utf8(),
            nonce, scannerNonce, expiresAt.bytes(),
        )
    }

    private fun helloSigned(
        ids: Ids,
        showerKeys: PublicKeys,
        scannerKeys: PublicKeys,
        nonce: ByteArray,
        scannerNonce: ByteArray,
        expiresAt: Long,
        sealedHash: ByteArray,
    ) = fields(
        "selfpush/e2ee/v2/pairing/hello".utf8(),
        ids.me.serverInstanceId.utf8(), ids.me.username.utf8(),
        ids.showerId.utf8(), showerKeys.encryption, showerKeys.signing,
        ids.scannerId.utf8(), scannerKeys.encryption, scannerKeys.signing,
        nonce, scannerNonce, expiresAt.bytes(), sealedHash,
    )

    /** Everything both devices agreed on; the showing device signs it and both derive the words from it. */
    private fun transcript(
        ids: Ids,
        showerKeys: PublicKeys,
        scannerKeys: PublicKeys,
        nonce: ByteArray,
        scannerNonce: ByteArray,
        expiresAt: Long,
        helloSealedHash: ByteArray,
        answerSealedHash: ByteArray,
    ) = fields(
        "selfpush/e2ee/v2/pairing/transcript".utf8(),
        ids.me.serverInstanceId.utf8(), ids.me.username.utf8(),
        ids.showerId.utf8(), showerKeys.encryption, showerKeys.signing,
        ids.scannerId.utf8(), scannerKeys.encryption, scannerKeys.signing,
        nonce, scannerNonce, expiresAt.bytes(), helloSealedHash, answerSealedHash,
    )

    /** The showing device's proof that it read the challenge: a hash, never the challenge itself. */
    private fun proof(challenge: ByteArray, transcript: ByteArray) =
        sha256(fields("selfpush/e2ee/v2/pairing/response".utf8(), challenge, transcript))

    internal fun words(transcript: ByteArray, scannerChallenge: ByteArray, showerChallenge: ByteArray): List<String> {
        var value = BigInteger(1, sha256(fields("selfpush/e2ee/v1/pairing/words".utf8(), transcript, scannerChallenge, showerChallenge)))
        val size = BigInteger.valueOf(pairingWords.size.toLong())
        return List(WORD_COUNT) {
            val (quotient, remainder) = value.divideAndRemainder(size)
            value = quotient
            pairingWords[remainder.toInt()]
        }
    }

    private fun message(kind: Byte, vararg values: ByteArray): ByteArray = byteArrayOf(VERSION, kind) + fields(*values)

    private inline fun parse(
        bytes: ByteArray,
        kind: Byte,
        count: Int,
        fail: (PairingResult.Failure) -> Nothing,
    ): List<ByteArray> {
        if (bytes.size < 2 || bytes[0] != VERSION) fail(PairingResult.Failure(PairingFailure.NOT_A_PAIRING_CODE))
        if (bytes[1] != kind) {
            fail(
                PairingResult.Failure(
                    if (bytes[1] in CODE..ANSWER) PairingFailure.WRONG_STEP else PairingFailure.NOT_A_PAIRING_CODE,
                ),
            )
        }
        val fields = readFields(bytes, 2)
        if (fields == null || fields.size != count) fail(PairingResult.Failure(PairingFailure.NOT_A_PAIRING_CODE))
        return fields
    }

    private fun failure(reason: PairingFailure) = PairingResult.Failure(reason)

    private fun publicKeys(encryption: ByteArray, signing: ByteArray): PublicKeys? =
        if (encryption.size != KEY_SIZE || signing.size != KEY_SIZE || encryption.contentEquals(signing)) null
        else PublicKeys(encryption, signing)

    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()
}

/**
 * Vouching: a paired device signs that another device of the account holds
 * certain keys, so devices that accepted the voucher accept that device too.
 */
object Vouching {
    /** [me]'s signature over [subject]'s ID and keys. */
    fun vouch(me: PairingIdentity, subject: PairedPeer): ByteArray {
        require(subject.deviceId != me.deviceId) { "A device can't vouch for itself" }
        return me.keys.sign(SignatureDomain.DEVICE_VOUCH, statement(me.serverInstanceId, me.username, me.deviceId, subject))
    }

    /** True when [signature] is [voucherId]'s vouch, made with [voucherKeys], for [subject]. */
    fun verify(
        serverInstanceId: String,
        username: String,
        voucherId: String,
        voucherKeys: PublicKeys,
        subject: PairedPeer,
        signature: ByteArray,
    ): Boolean = voucherId != subject.deviceId && DeviceCrypto.verify(
        voucherKeys,
        SignatureDomain.DEVICE_VOUCH,
        statement(serverInstanceId, username, voucherId, subject),
        signature,
    )

    private fun statement(serverInstanceId: String, username: String, voucherId: String, subject: PairedPeer) = fields(
        "selfpush/e2ee/v1/vouch".utf8(),
        serverInstanceId.utf8(), username.utf8(), voucherId.utf8(),
        subject.deviceId.utf8(), subject.keys.encryption, subject.keys.signing,
    )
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
