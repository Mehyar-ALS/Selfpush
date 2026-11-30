package mby.selfpush.core.network

import java.io.IOException

/** The result of one call to the Selfpush server. Calls never throw for HTTP or network problems. */
sealed interface ApiResult<out T> {
    data class Success<T>(val value: T) : ApiResult<T>

    /** The server answered with an error status. [code] is the Selfpush error code, if the body had one. */
    data class HttpError(val status: Int, val code: String?, val message: String?) : ApiResult<Nothing> {
        /**
         * True when Selfpush itself says the device credential is no longer valid.
         * A bare 401 without a Selfpush error body (a proxy, a captive portal) does
         * not count, so a misconfigured proxy can't wipe the enrollment.
         */
        val credentialRejected: Boolean
            get() = status == 401 && (code == "DEVICE_REVOKED" || code == "UNAUTHENTICATED")

        /** The account is disabled on the server. The credential stays valid. */
        val accountDisabled: Boolean
            get() = status == 403 && code == "ACCOUNT_DISABLED"

        val retryable: Boolean
            get() = status == 408 || status == 429 || status >= 500
    }

    data class NetworkError(val cause: IOException) : ApiResult<Nothing>

    /** The server answered 2xx with a body the app can't use. */
    data class InvalidResponse(val reason: String) : ApiResult<Nothing>
}
