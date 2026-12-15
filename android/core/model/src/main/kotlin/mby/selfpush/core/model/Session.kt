package mby.selfpush.core.model

/** This phone's enrollment with a Selfpush server. The credential is not part of it. */
data class Session(
    val server: String,
    val deviceId: String,
    val deviceName: String,
    val username: String,
    /** False when the server leaves titles off pushes: the app neither asks for nor shows them. */
    val pushTitles: Boolean = true,
)

/** Why the app returned to onboarding. */
enum class SignOutReason {
    /** The server rejected the credential: revoked on the website, or unknown to the server. */
    REVOKED,

    /** The user removed this device from the app. */
    REMOVED,

    /** The stored credential could no longer be decrypted. */
    CREDENTIAL_LOST,
}

sealed interface SessionState {
    data object Loading : SessionState

    data class SignedOut(val reason: SignOutReason?) : SessionState

    data class SignedIn(val session: Session, val accountDisabled: Boolean) : SessionState
}

/** Push delivery state as the app knows it; the distributor itself is checked separately. */
data class PushStatus(
    /** The UnifiedPush endpoint, once the distributor has sent one. */
    val endpoint: String? = null,
    /** True once the server confirmed the current endpoint. */
    val registeredWithServer: Boolean = false,
    val lastHintAtMillis: Long? = null,
    val problem: PushProblem? = null,
)

sealed interface PushProblem {
    /** The distributor could not register the app. */
    data class DistributorFailed(val reason: String) : PushProblem

    /** The server refused the endpoint, for example one on a private address. */
    data class EndpointRejected(val message: String) : PushProblem
}
