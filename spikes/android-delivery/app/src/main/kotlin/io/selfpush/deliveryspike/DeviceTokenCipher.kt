package io.selfpush.deliveryspike

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Seals the device token with a non-exportable Android Keystore AES-GCM key. */
internal object DeviceTokenCipher {
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "selfpush_device_token"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun encrypt(token: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val sealed = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        return encode(cipher.iv) + ":" + encode(sealed)
    }

    /** Throws GeneralSecurityException or IllegalArgumentException if the value cannot be opened. */
    fun decrypt(value: String): String {
        val iv = Base64.decode(value.substringBefore(':'), Base64.NO_WRAP)
        val sealed = Base64.decode(value.substringAfter(':', ""), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, iv))
        return cipher.doFinal(sealed).toString(Charsets.UTF_8)
    }

    fun delete() {
        try {
            keyStore().deleteEntry(ALIAS)
        } catch (_: GeneralSecurityException) {
        }
    }

    private fun keyStore() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun key(create: Boolean): SecretKey {
        (keyStore().getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) throw GeneralSecurityException("Device token key is missing")
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
}
