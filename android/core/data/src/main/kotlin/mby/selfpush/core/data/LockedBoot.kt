package mby.selfpush.core.data

import android.content.Context
import android.util.AtomicFile
import androidx.datastore.core.DataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.DeviceCredential
import mby.selfpush.core.network.SelfpushApi

/**
 * Lets Selfpush's own connection say that pushes wait while the phone is still
 * locked after a reboot. Until the first unlock Android keeps the app's normal
 * storage closed, so the inbox, the keys and the credential can't be read.
 *
 * While the built-in connection delivers, [follow] keeps a copy of the device
 * credential, still sealed by the Keystore key, in device-protected storage,
 * which Android opens at boot. Before the first unlock, [watch] holds the live
 * stream open with it and asks the server how many pushes wait for this phone.
 * It never fetches a push, so nothing is stored or shown before the unlock and
 * senders keep seeing the pushes as not yet received.
 */
@Singleton
class LockedBoot @Inject internal constructor(
    @param:ApplicationContext context: Context,
    private val store: DataStore<LocalState>,
    private val cipher: TokenCipher,
    private val api: SelfpushApi,
) {
    private val file = AtomicFile(File(context.createDeviceProtectedStorageContext().filesDir, FILE_NAME))
    private val lock = Mutex()

    /**
     * Keeps the copy in step with the session while [connectionNeeded] says
     * the built-in connection delivers; removes it otherwise. Call only once
     * the phone is unlocked, and keep it running.
     */
    suspend fun follow(connectionNeeded: Flow<Boolean?>) {
        combine(store.data.map { it.session }, connectionNeeded.filterNotNull()) { session, needed ->
            if (needed && session != null) Copy(session.server, session.deviceId, session.sealedToken) else null
        }.distinctUntilChanged().collect { copy ->
            try {
                write(copy)
            } catch (_: IOException) {
                // The connection then waits for the unlock, as before; the next change tries again.
            }
        }
    }

    /** Whether a copy is kept, so the connection should start before the first unlock. */
    suspend fun kept(): Boolean = read() != null

    /**
     * Holds the live stream open with the kept copy and calls [onWaiting] with
     * the number of waiting pushes at the start and after every change. Returns
     * when there is no usable copy or the server refuses the credential.
     */
    suspend fun watch(onWaiting: (Int) -> Unit) = coroutineScope {
        val copy = read() ?: return@coroutineScope
        val token = cipher.open(copy.sealedToken) ?: return@coroutineScope
        val credential = DeviceCredential(copy.server, copy.deviceId, token)
        val signals = Channel<Unit>(Channel.CONFLATED)
        val checker = launch {
            for (signal in signals) {
                val result = api.waitingPushes(credential)
                if (result is ApiResult.Success) onWaiting(result.value)
            }
        }
        var wait = MIN_WAIT_MS
        while (true) {
            val result = api.live(credential) { signals.trySend(Unit) }
            when (result) {
                is ApiResult.Success -> wait = MIN_WAIT_MS
                // Revoked or disabled: the app signs out at the unlock; until then, stay quiet.
                is ApiResult.HttpError -> if (result.credentialRejected || result.accountDisabled) break
                else -> Unit
            }
            delay(wait)
            wait = (wait * 2).coerceAtMost(MAX_WAIT_MS)
        }
        checker.cancel()
    }

    private suspend fun read(): Copy? = lock.withLock {
        withContext(Dispatchers.IO) {
            try {
                Json.decodeFromString(Copy.serializer(), file.readFully().decodeToString())
            } catch (_: IOException) {
                null
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    private suspend fun write(copy: Copy?) = lock.withLock {
        withContext(Dispatchers.IO) {
            if (copy == null) {
                file.delete()
                return@withContext
            }
            val out = file.startWrite()
            try {
                out.write(Json.encodeToString(Copy.serializer(), copy).encodeToByteArray())
                file.finishWrite(out)
            } catch (e: IOException) {
                file.failWrite(out)
                throw e
            }
        }
    }

    @Serializable
    private data class Copy(val server: String, val deviceId: String, val sealedToken: String)

    private companion object {
        const val FILE_NAME = "locked-boot.json"
        const val MIN_WAIT_MS = 5_000L
        const val MAX_WAIT_MS = 60_000L
    }
}
