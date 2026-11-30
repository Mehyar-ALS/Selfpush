package mby.selfpush.core.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject

/** Seals the device credential before it is written to disk. */
interface TokenCipher {
    fun seal(token: String): String

    /** Returns null when the value can't be opened, for example after the key was lost. */
    fun open(sealed: String): String?

    fun forget()
}

/** AES-GCM with a non-exportable Android Keystore key; Android backup can't restore it to another phone. */
internal class KeystoreTokenCipher @Inject constructor() : TokenCipher {
    override fun seal(token: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val sealed = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        return encoder.encodeToString(cipher.iv) + ":" + encoder.encodeToString(sealed)
    }

    override fun open(sealed: String): String? = try {
        val iv = decoder.decode(sealed.substringBefore(':'))
        val body = decoder.decode(sealed.substringAfter(':', ""))
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val key = key(create = false) ?: return null
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.doFinal(body).toString(Charsets.UTF_8)
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    override fun forget() {
        try {
            keyStore().deleteEntry(ALIAS)
        } catch (_: GeneralSecurityException) {
        }
    }

    private fun keyStore() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun key(create: Boolean): SecretKey? {
        (keyStore().getKey(ALIAS, null) as? SecretKey)?.let { return it }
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
        const val ALIAS = "selfpush_device_token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        val encoder: Base64.Encoder = Base64.getEncoder()
        val decoder: Base64.Decoder = Base64.getDecoder()
    }
}
