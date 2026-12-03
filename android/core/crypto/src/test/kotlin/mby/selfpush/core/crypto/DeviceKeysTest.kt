package mby.selfpush.core.crypto

import java.security.GeneralSecurityException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceKeysTest {
    // RFC 7748, section 6.1 (Alice).
    private val x25519Private = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
    private val x25519Public = hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")

    // RFC 8032, section 7.1, TEST 1.
    private val ed25519Seed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    private val ed25519Public = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
    private val ed25519EmptySignature = hex(
        "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
    )

    private val vectorKeys = DeviceKeys.decode(byteArrayOf(1) + x25519Private + ed25519Seed)

    @Test
    fun publicKeysFollowTheRfcVectors() {
        assertArrayEquals(x25519Public, vectorKeys.publicKeys.encryption)
        assertArrayEquals(ed25519Public, vectorKeys.publicKeys.signing)
    }

    @Test
    fun keyIdsMatchTheServer() {
        // The Go server's cryptoKeyID: lowercase hex SHA-256 of the 32 raw bytes.
        assertEquals("300c9c9603b92a4b39ed3958bf9240114804db4fd373012c0ca47432d63425ae", vectorKeys.publicKeys.encryptionKeyId)
        assertEquals("21fe31dfa154a261626bf854046fd2271b7bed4b6abe45aa58877ef47f9721b9", vectorKeys.publicKeys.signingKeyId)
    }

    @Test
    fun publicKeysUseUnpaddedBase64Url() {
        assertEquals("hSDwCYkwp1R0i33ctD73Wg2_Og0mOBr066SpjqqbTmo", vectorKeys.publicKeys.encodedEncryption)
        val decoded = PublicKeys.decode(vectorKeys.publicKeys.encodedEncryption, vectorKeys.publicKeys.encodedSigning)
        assertEquals(vectorKeys.publicKeys, decoded)
    }

    @Test
    fun decodingRefusesNonCanonicalPublicKeys() {
        val signing = vectorKeys.publicKeys.encodedSigning
        assertNull(PublicKeys.decode("hSDwCYkwp1R0i33ctD73Wg2_Og0mOBr066SpjqqbTmo=", signing))
        assertNull(PublicKeys.decode("hSDwCYkwp1R0i33ctD73Wg2/Og0mOBr066SpjqqbTmo", signing))
        assertNull(PublicKeys.decode("hSDwCYkwp1R0i33ctD73Wg2_Og0mOBr066SpjqqbTm", signing))
        assertNull(PublicKeys.decode("hSDwCYkwp1R0i33ctD73Wg2_Og0mOBr066SpjqqbTmp", signing))
        assertNull(PublicKeys.decode(signing, signing))
    }

    @Test
    fun rawEd25519MatchesTheRfcSignature() {
        assertTrue(ed25519Verify(ed25519Public, ByteArray(0), ed25519EmptySignature))
    }

    @Test
    fun generatedKeysSurviveEncoding() {
        val keys = DeviceKeys.generate()
        val restored = DeviceKeys.decode(keys.encode())
        assertEquals(keys.publicKeys, restored.publicKeys)
        assertNotEquals(keys.publicKeys, DeviceKeys.generate().publicKeys)
        assertFalse(keys.toString().contains(keys.encode().toHex()))
    }

    @Test
    fun decodingRefusesDamagedPrivateMaterial() {
        val encoded = DeviceKeys.generate().encode()
        assertThrows(GeneralSecurityException::class.java) { DeviceKeys.decode(encoded.copyOf(encoded.size - 1)) }
        assertThrows(GeneralSecurityException::class.java) { DeviceKeys.decode(byteArrayOf(2) + encoded.copyOfRange(1, encoded.size)) }
    }

    @Test
    fun signaturesVerifyOnlyInTheirDomain() {
        val keys = DeviceKeys.generate()
        val message = "transcript".encodeToByteArray()
        val signature = keys.sign(SignatureDomain.PAIRING_TRANSCRIPT, message)
        assertTrue(DeviceCrypto.verify(keys.publicKeys, SignatureDomain.PAIRING_TRANSCRIPT, message, signature))
        assertFalse(DeviceCrypto.verify(keys.publicKeys, SignatureDomain.MESSAGE_ENVELOPE, message, signature))
        assertFalse(DeviceCrypto.verify(keys.publicKeys, SignatureDomain.PAIRING_TRANSCRIPT, "transcripT".encodeToByteArray(), signature))
        assertFalse(DeviceCrypto.verify(DeviceKeys.generate().publicKeys, SignatureDomain.PAIRING_TRANSCRIPT, message, signature))
        // A plain Ed25519 signature over the message is not a Selfpush signature.
        assertFalse(ed25519Verify(keys.publicKeys.signing, message, signature))
    }

    @Test
    fun hybridEncryptionOpensOnlyForTheRecipientAndContext() {
        val recipient = DeviceKeys.generate()
        val context = "route".encodeToByteArray()
        val plaintext = "a notification".encodeToByteArray()
        val sealed = DeviceCrypto.seal(recipient.publicKeys, EncryptionContext.MESSAGE_PAYLOAD, context, plaintext)

        assertArrayEquals(plaintext, recipient.open(EncryptionContext.MESSAGE_PAYLOAD, context, sealed))
        // Randomized: the same input never gives the same ciphertext.
        assertFalse(sealed.contentEquals(DeviceCrypto.seal(recipient.publicKeys, EncryptionContext.MESSAGE_PAYLOAD, context, plaintext)))
        assertThrows(GeneralSecurityException::class.java) {
            DeviceKeys.generate().open(EncryptionContext.MESSAGE_PAYLOAD, context, sealed)
        }
        assertThrows(GeneralSecurityException::class.java) {
            recipient.open(EncryptionContext.MESSAGE_PAYLOAD, "other".encodeToByteArray(), sealed)
        }
        // A stored message can never be opened as a pairing challenge.
        assertThrows(GeneralSecurityException::class.java) {
            recipient.open(EncryptionContext.PAIRING_CHALLENGE, context, sealed)
        }
        val tampered = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertThrows(GeneralSecurityException::class.java) {
            recipient.open(EncryptionContext.MESSAGE_PAYLOAD, context, tampered)
        }
    }

    @Test
    fun hybridCiphertextIsRawHpke() {
        // No Tink key-ID prefix: a 32-byte encapsulated key, then AES-256-GCM output with a 16-byte tag.
        val sealed = DeviceCrypto.seal(vectorKeys.publicKeys, EncryptionContext.MESSAGE_PAYLOAD, ByteArray(0), ByteArray(10))
        assertEquals(32 + 10 + 16, sealed.size)
    }

    private fun hex(value: String) = value.hexToByteArray()

    private fun ByteArray.toHex() = toHexString()
}
