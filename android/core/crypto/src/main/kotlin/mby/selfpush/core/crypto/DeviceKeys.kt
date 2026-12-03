package mby.selfpush.core.crypto

import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HpkeParameters
import com.google.crypto.tink.hybrid.HpkePrivateKey
import com.google.crypto.tink.hybrid.HpkePublicKey
import com.google.crypto.tink.hybrid.HybridConfig2026
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import com.google.crypto.tink.subtle.X25519
import com.google.crypto.tink.util.Bytes
import com.google.crypto.tink.util.SecretBytes
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64

/** Length of every raw public and private key: X25519 and Ed25519 both use 32 bytes. */
const val KEY_SIZE = 32

/**
 * What a signature covers. Each domain has its own fixed label, so a
 * signature made for one purpose never verifies for another.
 */
enum class SignatureDomain(internal val label: String) {
    PAIRING_TRANSCRIPT("selfpush/e2ee/v1/sign/pairing-transcript"),
    MESSAGE_ENVELOPE("selfpush/e2ee/v1/sign/message-envelope"),
    DEVICE_VOUCH("selfpush/e2ee/v1/sign/device-vouch"),
}

/**
 * What a ciphertext is for. The label is part of the HPKE info, so a
 * ciphertext made for one purpose can't be opened as another.
 */
enum class EncryptionContext(internal val label: String) {
    PAIRING_CHALLENGE("selfpush/e2ee/v1/hpke/pairing-challenge"),
    MESSAGE_PAYLOAD("selfpush/e2ee/v1/hpke/message-payload"),
}

/**
 * A device's two public keys as the server stores them: X25519 for
 * encryption and Ed25519 for signatures, 32 raw bytes each. Holding them does
 * not make a device trusted; only pairing does that.
 */
class PublicKeys(encryption: ByteArray, signing: ByteArray) {
    private val encryptionBytes = encryption.copyOf()
    private val signingBytes = signing.copyOf()

    init {
        require(encryptionBytes.size == KEY_SIZE && signingBytes.size == KEY_SIZE) { "Public keys must be $KEY_SIZE bytes" }
        require(!encryptionBytes.contentEquals(signingBytes)) { "Encryption and signing keys must differ" }
    }

    val encryption: ByteArray get() = encryptionBytes.copyOf()
    val signing: ByteArray get() = signingBytes.copyOf()

    /** Lowercase hex SHA-256 of the raw key, as the server reports it. */
    val encryptionKeyId: String = keyId(encryptionBytes)
    val signingKeyId: String = keyId(signingBytes)

    val encodedEncryption: String get() = encoder.encodeToString(encryptionBytes)
    val encodedSigning: String get() = encoder.encodeToString(signingBytes)

    override fun equals(other: Any?) = other is PublicKeys &&
        encryptionBytes.contentEquals(other.encryptionBytes) && signingBytes.contentEquals(other.signingBytes)

    override fun hashCode() = 31 * encryptionBytes.contentHashCode() + signingBytes.contentHashCode()

    override fun toString() = "PublicKeys(encryption=$encryptionKeyId, signing=$signingKeyId)"

    companion object {
        /** Parses the server's unpadded base64url keys; null unless both are canonical and 32 bytes. */
        fun decode(encryption: String, signing: String): PublicKeys? {
            val e = decodeKey(encryption) ?: return null
            val s = decodeKey(signing) ?: return null
            if (e.contentEquals(s)) return null
            return PublicKeys(e, s)
        }

        private fun decodeKey(value: String): ByteArray? {
            val bytes = try {
                decoder.decode(value)
            } catch (_: IllegalArgumentException) {
                return null
            }
            // Reject padding, other alphabets, and non-zero trailing bits.
            if (bytes.size != KEY_SIZE || encoder.encodeToString(bytes) != value) return null
            return bytes
        }
    }
}

/**
 * This device's private keys. [encode] gives the bytes to seal for storage;
 * they must never leave the device.
 */
class DeviceKeys private constructor(
    private val encryptionPrivate: ByteArray,
    private val signingSeed: ByteArray,
) {
    val publicKeys: PublicKeys = try {
        PublicKeys(
            X25519.publicFromPrivate(encryptionPrivate),
            Ed25519Sign.KeyPair.newKeyPairFromSeed(signingSeed).publicKey,
        )
    } catch (e: IllegalArgumentException) {
        throw GeneralSecurityException("Unusable key pair", e)
    }

    private val signer = Ed25519Sign(signingSeed)

    private val decrypter: HybridDecrypt by lazy {
        val publicKey = HpkePublicKey.create(hpkeParameters, Bytes.copyFrom(publicKeys.encryption), null)
        val privateKey = HpkePrivateKey.create(
            publicKey,
            SecretBytes.copyFrom(encryptionPrivate, InsecureSecretKeyAccess.get()),
        )
        primitive(privateKey, HybridDecrypt::class.java)
    }

    /** Version byte, then the X25519 private key, then the Ed25519 seed. */
    fun encode(): ByteArray = byteArrayOf(FORMAT_VERSION) + encryptionPrivate + signingSeed

    fun sign(domain: SignatureDomain, message: ByteArray): ByteArray = signer.sign(domainSeparated(domain.label, message))

    /** Opens a ciphertext made by [DeviceCrypto.seal] for this device. Throws if anything was changed. */
    fun open(context: EncryptionContext, associated: ByteArray, ciphertext: ByteArray): ByteArray =
        decrypter.decrypt(ciphertext, domainSeparated(context.label, associated))

    override fun toString() = "DeviceKeys($publicKeys)"

    companion object {
        private const val FORMAT_VERSION: Byte = 1
        private const val ENCODED_SIZE = 1 + 2 * KEY_SIZE

        fun generate(): DeviceKeys {
            val seed = SecretBytes.randomBytes(KEY_SIZE).toByteArray(InsecureSecretKeyAccess.get())
            return DeviceKeys(X25519.generatePrivateKey(), seed)
        }

        fun decode(encoded: ByteArray): DeviceKeys {
            if (encoded.size != ENCODED_SIZE || encoded[0] != FORMAT_VERSION) {
                throw GeneralSecurityException("Unknown key format")
            }
            return DeviceKeys(encoded.copyOfRange(1, 1 + KEY_SIZE), encoded.copyOfRange(1 + KEY_SIZE, ENCODED_SIZE))
        }
    }
}

object DeviceCrypto {
    /** Checks a signature made by [DeviceKeys.sign] in [domain]. */
    fun verify(signer: PublicKeys, domain: SignatureDomain, message: ByteArray, signature: ByteArray): Boolean =
        ed25519Verify(signer.signing, domainSeparated(domain.label, message), signature)

    /**
     * Encrypts to one recipient with HPKE (X25519, HKDF-SHA256, AES-256-GCM).
     * [associated] is bound as HPKE info; the same bytes are needed to open it.
     * This gives privacy only: the recipient can't tell who sent it without a signature.
     */
    fun seal(recipient: PublicKeys, context: EncryptionContext, associated: ByteArray, plaintext: ByteArray): ByteArray {
        val publicKey = HpkePublicKey.create(hpkeParameters, Bytes.copyFrom(recipient.encryption), null)
        return primitive(publicKey, HybridEncrypt::class.java)
            .encrypt(plaintext, domainSeparated(context.label, associated))
    }
}

/** Raw Ed25519, without a domain label. */
internal fun ed25519Verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
    Ed25519Verify(publicKey).verify(signature, message)
    true
} catch (_: GeneralSecurityException) {
    false
}

fun keyId(publicKey: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(publicKey).toHexString()

/** Label, a zero byte, then the data. Labels contain no zero byte, so no two inputs collide. */
private fun domainSeparated(label: String, data: ByteArray) = label.encodeToByteArray() + 0 + data

// NO_PREFIX: the ciphertext is plain RFC 9180 output (encapsulated key, then
// AEAD ciphertext), with no Tink key-ID prefix to keep compatible.
private val hpkeParameters: HpkeParameters = HpkeParameters.builder()
    .setKemId(HpkeParameters.KemId.DHKEM_X25519_HKDF_SHA256)
    .setKdfId(HpkeParameters.KdfId.HKDF_SHA256)
    .setAeadId(HpkeParameters.AeadId.AES_256_GCM)
    .setVariant(HpkeParameters.Variant.NO_PREFIX)
    .build()

private fun <P> primitive(key: com.google.crypto.tink.Key, type: Class<P>): P = KeysetHandle.newBuilder()
    .addEntry(KeysetHandle.importKey(key).withRandomId().makePrimary())
    .build()
    .getPrimitive(HybridConfig2026.get(), type)

private val encoder = Base64.getUrlEncoder().withoutPadding()
private val decoder = Base64.getUrlDecoder()
