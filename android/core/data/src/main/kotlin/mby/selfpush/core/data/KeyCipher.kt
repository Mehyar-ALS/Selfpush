package mby.selfpush.core.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject

/**
 * Seals the end-to-end private keys before they are written to disk. [associated]
 * is authenticated with the data, so a sealed value opens only for the
 * purpose and keys it was sealed for.
 */
interface KeyCipher {
    /** Throws [GeneralSecurityException] when Android can't make or use the wrapping key. */
    fun seal(plain: ByteArray, associated: ByteArray): String

    /**
     * Returns null when the value is gone for good: the wrapping key no longer
     * exists, or the value or [associated] doesn't match. Throws
     * [GeneralSecurityException] for a failure that may pass, such as a busy Keystore.
     */
    fun open(sealed: String, associated: ByteArray): ByteArray?
}

/**
 * AES-GCM with its own non-exportable Android Keystore key, separate from the
 * credential's. The asymmetric keys themselves are app-managed, not hardware-bound.
 */
internal class KeystoreKeyCipher @Inject constructor() : KeyCipher {
    override fun seal(plain: ByteArray, associated: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        cipher.updateAAD(associated)
        val sealed = cipher.doFinal(plain)
        return encoder.encodeToString(cipher.iv) + ":" + encoder.encodeToString(sealed)
    }

    override fun open(sealed: String, associated: ByteArray): ByteArray? {
        val iv: ByteArray
        val body: ByteArray
        try {
            iv = decoder.decode(sealed.substringBefore(':'))
            body = decoder.decode(sealed.substringAfter(':', ""))
        } catch (_: IllegalArgumentException) {
            return null
        }
        val key = key(create = false) ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(associated)
            cipher.doFinal(body)
        } catch (_: AEADBadTagException) {
            null
        } catch (_: InvalidAlgorithmParameterException) {
            // A damaged IV.
            null
        }
    }

    private fun key(create: Boolean): SecretKey? {
        val store = KeyStore.getInstance(PROVIDER)
        try {
            store.load(null)
        } catch (e: IOException) {
            throw GeneralSecurityException("Android Keystore unavailable", e)
        }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "selfpush_e2ee_keys"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        val encoder: Base64.Encoder = Base64.getEncoder()
        val decoder: Base64.Decoder = Base64.getDecoder()
    }
}
