package mby.selfpush.core.network

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.coroutines.executeAsync
import java.io.IOException

/** The Selfpush device API. It keeps no state; callers pass the server and credential. */
@Singleton
class SelfpushApi @Inject constructor(private val client: OkHttpClient) {

    suspend fun exchange(server: String, key: String, deviceName: String): ApiResult<Enrolled> {
        val url = apiUrl(server, "enrollments", "exchange") ?: return invalidServer(server)
        val body = jsonBody(ExchangeRequest.serializer(), ExchangeRequest(key, deviceName))
        return call(Request.Builder().url(url).post(body).build(), ExchangeResponse.serializer()) { response ->
            when {
                !response.tokenType.equals("Bearer", ignoreCase = true) -> null
                !DEVICE_ID.matches(response.device.id) -> null
                !TOKEN.matches(response.token) -> null
                else -> Enrolled(
                    DeviceCredential(server, response.device.id, response.token),
                    response.device.name,
                    response.username,
                )
            }
        }
    }

    suspend fun me(credential: DeviceCredential): ApiResult<Me> {
        val url = apiUrl(credential.server, "me") ?: return invalidServer(credential.server)
        return call(authorized(url, credential).get().build(), MeResponse.serializer()) { response ->
            val device = response.device?.takeIf { it.id == credential.deviceId } ?: return@call null
            Me(response.username, response.isAdmin, device.name, device.pushRegistered)
        }
    }

    suspend fun putPushEndpoint(credential: DeviceCredential, endpoint: String): ApiResult<Unit> {
        val url = pushEndpointUrl(credential) ?: return invalidServer(credential.server)
        val body = jsonBody(PushEndpointRequest.serializer(), PushEndpointRequest(endpoint))
        return callNoContent(authorized(url, credential).put(body).build())
    }

    suspend fun deletePushEndpoint(credential: DeviceCredential): ApiResult<Unit> {
        val url = pushEndpointUrl(credential) ?: return invalidServer(credential.server)
        return callNoContent(authorized(url, credential).delete().build())
    }

    /** Revokes this device on the server; the credential stops working immediately. */
    suspend fun revokeSelf(credential: DeviceCredential): ApiResult<Unit> {
        val url = apiUrl(credential.server, "devices", credential.deviceId) ?: return invalidServer(credential.server)
        return callNoContent(authorized(url, credential).delete().build())
    }

    private fun pushEndpointUrl(credential: DeviceCredential) =
        apiUrl(credential.server, "devices", credential.deviceId, "push-endpoint")

    private fun apiUrl(server: String, vararg segments: String): HttpUrl? {
        val base = server.toHttpUrlOrNull() ?: return null
        return base.newBuilder()
            .encodedPath("/")
            .addPathSegment("api")
            .addPathSegment("v1")
            .apply { segments.forEach(::addPathSegment) }
            .build()
    }

    private fun authorized(url: HttpUrl, credential: DeviceCredential) =
        Request.Builder().url(url).header("Authorization", "Bearer ${credential.token}")

    private fun <T> jsonBody(serializer: KSerializer<T>, value: T): RequestBody =
        json.encodeToString(serializer, value).toRequestBody(JSON)

    private suspend fun callNoContent(request: Request): ApiResult<Unit> = execute(request) { _, _ ->
        ApiResult.Success(Unit)
    }

    private suspend fun <D, T> call(
        request: Request,
        serializer: KSerializer<D>,
        map: (D) -> T?,
    ): ApiResult<T> = execute(request) { _, body ->
        val decoded = try {
            json.decodeFromString(serializer, body)
        } catch (_: SerializationException) {
            return@execute ApiResult.InvalidResponse("unexpected response from ${request.url.encodedPath}")
        } catch (_: IllegalArgumentException) {
            return@execute ApiResult.InvalidResponse("unexpected response from ${request.url.encodedPath}")
        }
        map(decoded)?.let { ApiResult.Success(it) }
            ?: ApiResult.InvalidResponse("unexpected response from ${request.url.encodedPath}")
    }

    private suspend fun <T> execute(
        request: Request,
        onSuccess: (Response, String) -> ApiResult<T>,
    ): ApiResult<T> = withContext(Dispatchers.IO) {
        try {
            client.newCall(request.newBuilder().header("Accept", "application/json").build())
                .executeAsync()
                .use { response ->
                    val body = readCapped(response) ?: return@use ApiResult.InvalidResponse("response too large")
                    if (response.isSuccessful) onSuccess(response, body) else httpError(response.code, body)
                }
        } catch (e: IOException) {
            ApiResult.NetworkError(e)
        }
    }

    private fun readCapped(response: Response): String? {
        val source = response.body.source()
        if (source.request(MAX_BODY_BYTES + 1)) return null
        return source.buffer.readUtf8()
    }

    private fun httpError(status: Int, body: String): ApiResult.HttpError {
        val error = try {
            json.decodeFromString(ErrorResponse.serializer(), body).error
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return ApiResult.HttpError(status, error?.code, error?.message?.takeIf(String::isNotBlank))
    }

    private fun invalidServer(server: String) = ApiResult.InvalidResponse("invalid server address $server")

    private companion object {
        val JSON = "application/json".toMediaType()
        val DEVICE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
        val TOKEN = Regex("^\\S{16,128}$")
        const val MAX_BODY_BYTES = 128L * 1024
        val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }
    }
}
