package mby.selfpush.core.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The device credential and where it is valid. */
data class DeviceCredential(val server: String, val deviceId: String, val token: String) {
    override fun toString() = "DeviceCredential(server=$server, deviceId=$deviceId, token=<redacted>)"
}

data class Enrolled(val credential: DeviceCredential, val deviceName: String, val username: String)

data class Me(val username: String, val isAdmin: Boolean, val deviceName: String, val pushRegistered: Boolean)

@Serializable
internal data class ExchangeRequest(val key: String, val name: String)

@Serializable
internal data class PushEndpointRequest(val endpoint: String)

@Serializable
internal data class DeviceJson(
    val id: String,
    val name: String,
    @SerialName("push_registered") val pushRegistered: Boolean = false,
)

@Serializable
internal data class ExchangeResponse(
    val device: DeviceJson,
    val username: String,
    val token: String,
    @SerialName("token_type") val tokenType: String,
)

@Serializable
internal data class MeResponse(
    val username: String,
    @SerialName("is_admin") val isAdmin: Boolean = false,
    val device: DeviceJson? = null,
)

@Serializable
internal data class ErrorResponse(val error: ErrorBody)

@Serializable
internal data class ErrorBody(val code: String, val message: String = "")
