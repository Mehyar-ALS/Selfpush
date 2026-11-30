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
import java.io.EOFException
import java.io.IOException
import java.time.Duration
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import mby.selfpush.core.model.AccountDevice
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.SendTarget
import okhttp3.Call

/** The Selfpush device API. It keeps no state; callers pass the server and credential. */
@Singleton
class SelfpushApi @Inject constructor(private val client: OkHttpClient) {

    /** The live stream idles between 25-second pings, so only a long silence means it is dead. */
    private val streamClient by lazy {
        client.newBuilder()
            .readTimeout(Duration.ofSeconds(60))
            .callTimeout(Duration.ZERO)
            .build()
    }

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

    /** One page of the push list, newest first, starting after [before] when it is set. */
    suspend fun listPushes(credential: DeviceCredential, before: String? = null, limit: Int = MAX_PAGE): ApiResult<PushPage> {
        val base = apiUrl(credential.server, "pushes") ?: return invalidServer(credential.server)
        val url = base.newBuilder()
            .addQueryParameter("limit", limit.toString())
            .apply { if (before != null) addQueryParameter("before", before) }
            .build()
        return call(authorized(url, credential).get().build(), PushListResponse.serializer(), MAX_PAGE_BYTES) { r ->
            PushPage(r.pushes.map { it.toModel() ?: return@call null }, r.cursor, r.hasMore)
        }
    }

    /** Changes since [cursor]. A 410 with code CURSOR_EXPIRED means the list must be reloaded. */
    suspend fun events(credential: DeviceCredential, cursor: Long): ApiResult<EventPage> {
        val base = apiUrl(credential.server, "events") ?: return invalidServer(credential.server)
        val url = base.newBuilder().addQueryParameter("cursor", cursor.toString()).build()
        return call(authorized(url, credential).get().build(), EventsResponse.serializer(), MAX_PAGE_BYTES) { r ->
            val pushes = r.events.sortedBy { it.seq }.map { it.push.toModel() ?: return@call null }
            EventPage(pushes, r.cursor, r.hasMore)
        }
    }

    /** Reads one push. When this device is a recipient, the server records it as received here. */
    suspend fun getPush(credential: DeviceCredential, id: String): ApiResult<InboxPush> {
        val url = apiUrl(credential.server, "pushes", id) ?: return invalidServer(credential.server)
        return call(authorized(url, credential).get().build(), PushJson.serializer()) { it.toModel() }
    }

    /** Reports that the user opened the push on this device. Repeating it is harmless. */
    suspend fun markOpened(credential: DeviceCredential, id: String): ApiResult<InboxPush> {
        val url = apiUrl(credential.server, "pushes", id, "opened") ?: return invalidServer(credential.server)
        val request = authorized(url, credential).post(ByteArray(0).toRequestBody()).build()
        return call(request, PushJson.serializer()) { it.toModel() }
    }

    /** The account's other active devices, oldest first. */
    suspend fun otherDevices(credential: DeviceCredential): ApiResult<List<AccountDevice>> {
        val url = apiUrl(credential.server, "devices") ?: return invalidServer(credential.server)
        return call(authorized(url, credential).get().build(), DevicesResponse.serializer()) { r ->
            r.devices
                .filter { !it.current && it.id != credential.deviceId }
                .map { AccountDevice(it.id, it.name) }
        }
    }

    /**
     * Sends a push. Every retry of one send must reuse [idempotencyKey] with
     * the same push and target; the server then answers with the push it
     * already made instead of making another.
     */
    suspend fun createPush(
        credential: DeviceCredential,
        idempotencyKey: String,
        push: OutgoingPush,
        target: SendTarget,
    ): ApiResult<InboxPush> {
        val url = apiUrl(credential.server, "pushes") ?: return invalidServer(credential.server)
        val request = CreatePushRequest(
            type = if (push.type == PushType.LINK) "link" else "note",
            title = push.title,
            body = push.body,
            url = push.url.takeIf { push.type == PushType.LINK },
            deviceIds = (target as? SendTarget.Device)?.let { listOf(it.id) },
            allDevices = true.takeIf { target == SendTarget.AllDevices },
        )
        val http = authorized(url, credential)
            .header("Idempotency-Key", idempotencyKey)
            .post(jsonBody(CreatePushRequest.serializer(), request))
            .build()
        return call(http, PushJson.serializer()) { it.toModel() }
    }

    /**
     * Holds the live stream open and calls [onSignal] once it connects and on
     * every change hint, until the stream ends or the coroutine is cancelled.
     * A stream that the server closes returns Success; the caller reconnects.
     */
    suspend fun live(credential: DeviceCredential, onSignal: () -> Unit): ApiResult<Unit> {
        val url = apiUrl(credential.server, "live") ?: return invalidServer(credential.server)
        val call = streamClient.newCall(authorized(url, credential).header("Accept", "text/event-stream").get().build())
        return coroutineScope {
            // A blocked read ignores coroutine cancellation; cancelling the call unblocks it.
            val watcher = launch { try { awaitCancellation() } finally { call.cancel() } }
            try {
                withContext(Dispatchers.IO) { readStream(call, onSignal) }
            } finally {
                watcher.cancel()
            }
        }
    }

    private fun readStream(call: Call, onSignal: () -> Unit): ApiResult<Unit> {
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    return httpError(response.code, readCapped(response, MAX_BODY_BYTES).orEmpty())
                }
                onSignal()
                val source = response.body.source()
                var event = ""
                while (true) {
                    val line = source.readUtf8LineStrict(MAX_STREAM_LINE)
                    when {
                        line.isEmpty() -> {
                            if (event == "changed") onSignal()
                            event = ""
                        }
                        line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                    }
                }
            }
        } catch (_: EOFException) {
            return ApiResult.Success(Unit)
        } catch (e: IOException) {
            return ApiResult.NetworkError(e)
        }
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
        maxBytes: Long = MAX_BODY_BYTES,
        map: (D) -> T?,
    ): ApiResult<T> = execute(request, maxBytes) { _, body ->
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
        maxBytes: Long = MAX_BODY_BYTES,
        onSuccess: (Response, String) -> ApiResult<T>,
    ): ApiResult<T> = withContext(Dispatchers.IO) {
        try {
            client.newCall(request.newBuilder().header("Accept", "application/json").build())
                .executeAsync()
                .use { response ->
                    val body = readCapped(response, maxBytes) ?: return@use ApiResult.InvalidResponse("response too large")
                    if (response.isSuccessful) onSuccess(response, body) else httpError(response.code, body)
                }
        } catch (e: IOException) {
            ApiResult.NetworkError(e)
        }
    }

    private fun readCapped(response: Response, maxBytes: Long): String? {
        val source = response.body.source()
        if (source.request(maxBytes + 1)) return null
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

        /** The server's largest page. */
        const val MAX_PAGE = 100

        /** 100 pushes with 10,000-character bodies and their recipients fit easily. */
        const val MAX_PAGE_BYTES = 8L * 1024 * 1024
        const val MAX_STREAM_LINE = 4096L
        val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }
    }
}
