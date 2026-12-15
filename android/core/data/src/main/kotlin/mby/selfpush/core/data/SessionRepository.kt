package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import mby.selfpush.core.database.InboxStore
import mby.selfpush.core.model.Session
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.model.SignOutReason
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.DeviceCredential
import mby.selfpush.core.network.SelfpushApi

sealed interface EnrollResult {
    data object Success : EnrollResult

    /** [detail] is the server's own message, when there is one. */
    data class Failed(val reason: EnrollFailure, val detail: String? = null) : EnrollResult
}

enum class EnrollFailure {
    INVALID_KEY,
    KEY_EXPIRED,
    KEY_USED,
    KEY_CANCELLED,
    RATE_LIMITED,
    NETWORK,
    NOT_SELFPUSH,
    SERVER,
    KEYSTORE,
}

enum class RefreshResult { OK, SIGNED_OUT, ACCOUNT_DISABLED, UNAVAILABLE }

enum class RemoveResult { REMOVED, UNAVAILABLE }

/**
 * Owns the enrollment and the device credential. Every authenticated call goes
 * through [authenticated], so a revoked credential signs the app out no matter
 * which call noticed it.
 */
@Singleton
class SessionRepository @Inject internal constructor(
    private val store: DataStore<LocalState>,
    private val cipher: TokenCipher,
    private val api: SelfpushApi,
    private val scheduler: PushEndpointScheduler,
    private val inbox: InboxStore,
) {
    val state: Flow<SessionState> = store.data.map { it.toSessionState() }.distinctUntilChanged()

    suspend fun enroll(server: String, key: String, deviceName: String): EnrollResult {
        val enrolled = when (val result = api.exchange(server, key, deviceName)) {
            is ApiResult.Success -> result.value
            is ApiResult.HttpError -> return EnrollResult.Failed(enrollFailure(result), result.message)
            is ApiResult.NetworkError -> return EnrollResult.Failed(EnrollFailure.NETWORK)
            is ApiResult.InvalidResponse -> return EnrollResult.Failed(EnrollFailure.NOT_SELFPUSH)
        }
        val sealed = try {
            cipher.seal(enrolled.credential.token)
        } catch (_: GeneralSecurityException) {
            // Without a place to keep the credential the enrollment is useless; give it back.
            api.revokeSelf(enrolled.credential)
            return EnrollResult.Failed(EnrollFailure.KEYSTORE)
        }
        // The inbox belongs to one enrollment; a new one starts empty.
        inbox.clear()
        val updated = store.updateData { current ->
            LocalState(
                session = StoredSession(
                    server = enrolled.credential.server,
                    deviceId = enrolled.credential.deviceId,
                    deviceName = enrolled.deviceName,
                    username = enrolled.username,
                    sealedToken = sealed,
                ),
                push = current.push.copy(serverEndpoint = null, endpointRejected = null),
                usedKeyHash = keyHash(key),
                theme = current.theme,
            )
        }
        if (updated.push.endpoint != null) scheduler.schedule()
        return EnrollResult.Success
    }

    /**
     * True when [key] already enrolled this app. Android replays the link that
     * started the task when it recreates the activity, and a spent key can't work.
     */
    suspend fun wasKeyUsed(key: String): Boolean = store.data.first().usedKeyHash == keyHash(key)

    /** Checks the enrollment with the server; called when the app comes to the foreground. */
    suspend fun refresh(): RefreshResult {
        val result = authenticated { api.me(it) } ?: return RefreshResult.SIGNED_OUT
        return when (result) {
            is ApiResult.Success -> {
                val me = result.value
                val state = store.updateData { current ->
                    val session = current.session ?: return@updateData current
                    current.copy(session = session.copy(deviceName = me.deviceName, username = me.username, pushTitles = me.pushTitles))
                }
                val push = state.push
                if (me.pushRegistered != (push.endpoint != null) || push.serverEndpoint != push.endpoint) {
                    scheduler.schedule()
                }
                RefreshResult.OK
            }
            is ApiResult.HttpError -> when {
                result.credentialRejected -> RefreshResult.SIGNED_OUT
                result.accountDisabled -> RefreshResult.ACCOUNT_DISABLED
                else -> RefreshResult.UNAVAILABLE
            }
            else -> RefreshResult.UNAVAILABLE
        }
    }

    /** Revokes this device on the server and forgets the enrollment. */
    suspend fun removeDevice(): RemoveResult {
        val result = authenticated { api.revokeSelf(it) } ?: return RemoveResult.REMOVED
        val gone = result is ApiResult.Success || (result is ApiResult.HttpError && result.credentialRejected)
        if (!gone) return RemoveResult.UNAVAILABLE
        signOut(SignOutReason.REMOVED, onlyIfSealed = null)
        return RemoveResult.REMOVED
    }

    suspend fun dismissSignOutReason() {
        store.updateData { it.copy(signOutReason = null) }
    }

    /**
     * Runs [call] with the stored credential. Returns null when the app is not
     * enrolled or the credential can't be read (which signs the app out).
     */
    internal suspend fun <T> authenticated(call: suspend (DeviceCredential) -> ApiResult<T>): ApiResult<T>? {
        val session = store.data.first().session ?: return null
        val token = cipher.open(session.sealedToken)
        if (token == null) {
            signOut(SignOutReason.CREDENTIAL_LOST, onlyIfSealed = session.sealedToken)
            return null
        }
        val result = call(DeviceCredential(session.server, session.deviceId, token))
        when {
            result is ApiResult.HttpError && result.credentialRejected ->
                signOut(SignOutReason.REVOKED, onlyIfSealed = session.sealedToken)
            result is ApiResult.HttpError && result.accountDisabled ->
                setAccountDisabled(session.sealedToken, true)
            result is ApiResult.Success ->
                setAccountDisabled(session.sealedToken, false)
        }
        return result
    }

    private suspend fun setAccountDisabled(sealed: String, disabled: Boolean) {
        store.updateData { current ->
            if (current.session?.sealedToken != sealed || current.accountDisabled == disabled) current
            else current.copy(accountDisabled = disabled)
        }
    }

    /**
     * Forgets the enrollment. With [onlyIfSealed], only when that credential is
     * still the stored one: a slow call that fails after the user enrolled
     * again must not wipe the new enrollment.
     */
    private suspend fun signOut(reason: SignOutReason, onlyIfSealed: String?) {
        var cleared = false
        store.updateData { current ->
            val session = current.session
            if (session == null || (onlyIfSealed != null && session.sealedToken != onlyIfSealed)) {
                current
            } else {
                cleared = true
                current.copy(
                    session = null,
                    signOutReason = reason,
                    accountDisabled = false,
                    shareTargetColors = emptyMap(),
                    unsentShareTargetColors = emptySet(),
                    // Without the sealed blob the private keys are gone for good.
                    crypto = null,
                    cryptoProblem = null,
                    pairedDevices = emptyList(),
                    receivedMessages = emptyList(),
                    seenEnvelopes = emptyList(),
                    rejectedEnvelopes = 0,
                    mirror = StoredMirror(),
                    sms = StoredSms(),
                    downloads = emptyMap(),
                    reportedSettings = null,
                    push = current.push.copy(serverEndpoint = null, endpointRejected = null),
                )
            }
        }
        if (cleared) {
            cipher.forget()
            inbox.clear()
        }
    }

    private fun enrollFailure(error: ApiResult.HttpError) = when (error.code) {
        "ENROLLMENT_INVALID" -> EnrollFailure.INVALID_KEY
        "ENROLLMENT_EXPIRED" -> EnrollFailure.KEY_EXPIRED
        "ENROLLMENT_USED" -> EnrollFailure.KEY_USED
        "ENROLLMENT_CANCELLED" -> EnrollFailure.KEY_CANCELLED
        "RATE_LIMITED" -> EnrollFailure.RATE_LIMITED
        null -> if (error.status >= 500) EnrollFailure.SERVER else EnrollFailure.NOT_SELFPUSH
        else -> EnrollFailure.SERVER
    }
}

private fun keyHash(key: String): String =
    MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray()).toHexString()

private fun LocalState.toSessionState(): SessionState {
    val stored = session ?: return SessionState.SignedOut(signOutReason)
    return SessionState.SignedIn(
        Session(stored.server, stored.deviceId, stored.deviceName, stored.username, stored.pushTitles),
        accountDisabled,
    )
}
