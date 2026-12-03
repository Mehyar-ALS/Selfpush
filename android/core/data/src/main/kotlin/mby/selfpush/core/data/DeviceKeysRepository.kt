package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import java.security.GeneralSecurityException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import mby.selfpush.core.crypto.DeviceKeys
import mby.selfpush.core.crypto.PublicKeys
import mby.selfpush.core.model.EncryptionStatus
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.SelfpushApi

/** Sets up this phone's encryption keys during sync. */
interface KeyRegistration {
    /** Returns the resulting status, or null while signed out. Safe to repeat. */
    suspend fun ensureRegistered(): EncryptionStatus?
}

/**
 * Owns this enrollment's end-to-end keys: makes them once, keeps the private
 * half sealed on the phone, and registers the public half with the server.
 * Keys are never replaced under a device ID; a phone that loses them must be
 * removed and enrolled again (see tasks/t7-e2ee.md).
 */
@Singleton
class DeviceKeysRepository @Inject internal constructor(
    private val store: DataStore<LocalState>,
    private val cipher: KeyCipher,
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
) : KeyRegistration {
    /** Null while signed out. */
    val status: Flow<EncryptionStatus?> = store.data.map { it.encryptionStatus() }.distinctUntilChanged()

    override suspend fun ensureRegistered(): EncryptionStatus? {
        val state = store.data.first()
        val deviceId = state.session?.deviceId ?: return null
        if (state.cryptoProblem == EncryptionStatus.KEYS_LOST) return EncryptionStatus.KEYS_LOST

        var crypto = state.crypto?.takeIf { it.deviceId == deviceId }
        val readable = try {
            crypto == null || open(crypto) != null
        } catch (_: GeneralSecurityException) {
            return setProblem(deviceId, EncryptionStatus.KEYSTORE_UNAVAILABLE)
        }
        if (crypto != null && !readable) {
            if (crypto.registered) return setProblem(deviceId, EncryptionStatus.KEYS_LOST)
            // The server never accepted these keys, so new ones are safe.
            crypto = null
        }
        if (crypto == null) {
            crypto = try {
                create(deviceId)
            } catch (_: GeneralSecurityException) {
                return setProblem(deviceId, EncryptionStatus.KEYSTORE_UNAVAILABLE)
            }
            val made = crypto
            store.updateData { current ->
                if (current.session?.deviceId != deviceId) current
                else current.copy(crypto = made, cryptoProblem = null)
            }
        }
        if (crypto.registered) return clearProblem(crypto)

        val registering = crypto
        val result = sessions.authenticated {
            api.putCryptoKeys(it, registering.encryptionPublicKey, registering.signingPublicKey)
        } ?: return null
        return when {
            result is ApiResult.Success -> {
                store.updateData { current ->
                    if (current.crypto != registering) current
                    else current.copy(crypto = registering.copy(registered = true), cryptoProblem = null)
                }
                EncryptionStatus.READY
            }
            result !is ApiResult.HttpError -> EncryptionStatus.PREPARING
            // The credential was rejected, which signed this phone out.
            result.credentialRejected -> null
            // The server holds other keys for this device: the ones it accepted are gone from here.
            result.code == "CRYPTO_KEYS_ALREADY_REGISTERED" -> setProblem(deviceId, EncryptionStatus.KEYS_LOST)
            result.code == "CRYPTO_SINGLE_ACCOUNT_REQUIRED" -> setProblem(deviceId, EncryptionStatus.NEEDS_ONE_ACCOUNT)
            result.code == "CRYPTO_KEY_IN_USE" -> {
                // Another device already has one of these keys; never use them. Make new ones next time.
                store.updateData { current -> if (current.crypto != registering) current else current.copy(crypto = null) }
                EncryptionStatus.PREPARING
            }
            else -> EncryptionStatus.PREPARING
        }
    }

    /** This phone's private keys, once the server has accepted them and they can be read. */
    internal suspend fun registeredKeys(): DeviceKeys? {
        val state = store.data.first()
        if (state.cryptoProblem != null) return null
        val crypto = state.crypto?.takeIf { it.registered && it.deviceId == state.session?.deviceId } ?: return null
        return try {
            open(crypto)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun create(deviceId: String): StoredCrypto {
        val keys = DeviceKeys.generate()
        val public = keys.publicKeys
        val plain = keys.encode()
        val sealed = try {
            cipher.seal(plain, associated(deviceId, public))
        } finally {
            plain.fill(0)
        }
        return StoredCrypto(
            deviceId = deviceId,
            sealedKeys = sealed,
            encryptionPublicKey = public.encodedEncryption,
            signingPublicKey = public.encodedSigning,
        )
    }

    /**
     * Null when the keys are gone for good: they don't open, or don't match the
     * public keys stored beside them. Throws [GeneralSecurityException] when the
     * Keystore fails in a way that may pass.
     */
    private fun open(crypto: StoredCrypto): DeviceKeys? {
        val public = PublicKeys.decode(crypto.encryptionPublicKey, crypto.signingPublicKey) ?: return null
        val plain = cipher.open(crypto.sealedKeys, associated(crypto.deviceId, public)) ?: return null
        val keys = try {
            DeviceKeys.decode(plain)
        } catch (_: GeneralSecurityException) {
            return null
        } finally {
            plain.fill(0)
        }
        return keys.takeIf { it.publicKeys == public }
    }

    private suspend fun setProblem(deviceId: String, problem: EncryptionStatus): EncryptionStatus {
        store.updateData { current ->
            if (current.session?.deviceId != deviceId) current else current.copy(cryptoProblem = problem)
        }
        return problem
    }

    private suspend fun clearProblem(crypto: StoredCrypto): EncryptionStatus {
        store.updateData { current ->
            if (current.crypto != crypto || current.cryptoProblem == null) current else current.copy(cryptoProblem = null)
        }
        return EncryptionStatus.READY
    }
}

/** Binds the sealed keys to their purpose, enrollment, and public keys. */
private fun associated(deviceId: String, public: PublicKeys): ByteArray =
    listOf("selfpush/e2ee/v1/keystore/device-keys", deviceId, public.encryptionKeyId, public.signingKeyId)
        .joinToString("\u0000")
        .encodeToByteArray()

private fun LocalState.encryptionStatus(): EncryptionStatus? {
    val deviceId = session?.deviceId ?: return null
    cryptoProblem?.let { return it }
    val crypto = crypto?.takeIf { it.deviceId == deviceId }
    return if (crypto?.registered == true) EncryptionStatus.READY else EncryptionStatus.PREPARING
}
