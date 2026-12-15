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
import java.time.Instant
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import mby.selfpush.core.model.AccountDevice
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.OutgoingFile
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.PushFile
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.SendTarget
import okhttp3.Call
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest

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

    /** The server drops a transfer that stalls for 60 seconds; give up a little later than that. */
    private val transferClient by lazy {
        client.newBuilder()
            .readTimeout(Duration.ofSeconds(75))
            .writeTimeout(Duration.ofSeconds(75))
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
            Me(response.username, response.isAdmin, device.name, device.pushRegistered, response.pushTitles)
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

    /**
     * Registers this device's public keys, unpadded base64url. The server keeps
     * the first keys it gets: the same keys again succeed, other keys return
     * 409 CRYPTO_KEYS_ALREADY_REGISTERED.
     */
    suspend fun putCryptoKeys(credential: DeviceCredential, encryptionPublicKey: String, signingPublicKey: String): ApiResult<Unit> {
        val url = apiUrl(credential.server, "devices", credential.deviceId, "crypto-keys")
            ?: return invalidServer(credential.server)
        val body = jsonBody(CryptoKeysRequest.serializer(), CryptoKeysRequest(encryptionPublicKey, signingPublicKey))
        return callNoContent(authorized(url, credential).put(body).build())
    }

    /** The account's active devices with their public keys, and the server's instance ID. */
    suspend fun cryptoRoster(credential: DeviceCredential): ApiResult<CryptoRoster> {
        val url = apiUrl(credential.server, "crypto", "roster") ?: return invalidServer(credential.server)
        return call(authorized(url, credential).get().build(), CryptoRosterResponse.serializer()) { r ->
            if (r.serverInstanceId.isBlank()) return@call null
            val devices = r.devices.map { d ->
                if (!DEVICE_ID.matches(d.id)) return@call null
                // A device is a candidate only with both keys; the data layer checks their encoding.
                val ready = d.cryptoReady && d.encryptionPublicKey != null && d.signingPublicKey != null
                RosterDevice(
                    d.id,
                    d.name,
                    d.encryptionPublicKey.takeIf { ready },
                    d.signingPublicKey.takeIf { ready },
                    if (ready) d.vouches.filter { DEVICE_ID.matches(it.by) }.map { RosterVouch(it.by, it.signature) } else emptyList(),
                )
            }
            if (devices.none { it.id == credential.deviceId }) return@call null
            CryptoRoster(r.serverInstanceId, devices)
        }
    }

    /** Stores this device's vouch for [subjectId]: a signature, unpadded base64url. */
    suspend fun putVouch(credential: DeviceCredential, subjectId: String, signature: String): ApiResult<Unit> {
        val url = apiUrl(credential.server, "crypto", "vouches", subjectId) ?: return invalidServer(credential.server)
        val body = jsonBody(VouchRequest.serializer(), VouchRequest(signature))
        return callNoContent(authorized(url, credential).put(body).build())
    }

    /** Leaves a pairing message for another device of the account; it expires after a few minutes. */
    suspend fun sendPairingMessage(credential: DeviceCredential, to: String, body: ByteArray): ApiResult<Unit> {
        val url = apiUrl(credential.server, "crypto", "pairing-messages") ?: return invalidServer(credential.server)
        val request = PairingMessageRequest(to, base64Url.encodeToString(body))
        return callNoContent(authorized(url, credential).post(jsonBody(PairingMessageRequest.serializer(), request)).build())
    }

    /** Takes the pairing messages waiting for this device; the server deletes them. */
    suspend fun takePairingMessages(credential: DeviceCredential): ApiResult<List<PairingMessage>> {
        val url = apiUrl(credential.server, "crypto", "pairing-messages") ?: return invalidServer(credential.server)
        return call(authorized(url, credential).get().build(), PairingMessagesResponse.serializer()) { r ->
            r.messages.mapNotNull { m ->
                val body = try {
                    java.util.Base64.getUrlDecoder().decode(m.body)
                } catch (_: IllegalArgumentException) {
                    return@mapNotNull null
                }
                PairingMessage(m.from, body).takeIf { DEVICE_ID.matches(m.from) }
            }
        }
    }

    /**
     * Stores one send: an envelope for each recipient, all or none. Repeating
     * the same send succeeds without storing it twice; 409
     * RECIPIENT_UNAVAILABLE means a recipient is gone and nothing was stored.
     */
    suspend fun sendEnvelopes(
        credential: DeviceCredential,
        messageId: ByteArray,
        expiresAt: Long,
        envelopes: List<Pair<String, ByteArray>>,
    ): ApiResult<Unit> {
        val url = apiUrl(credential.server, "crypto", "envelopes") ?: return invalidServer(credential.server)
        val request = EnvelopeSendRequest(
            base64Url.encodeToString(messageId),
            expiresAt,
            envelopes.map { (to, body) -> EnvelopeItemJson(to, base64Url.encodeToString(body)) },
        )
        return callNoContent(authorized(url, credential).post(jsonBody(EnvelopeSendRequest.serializer(), request)).build())
    }

    /** The envelopes waiting for this device, oldest first. Damaged entries are dropped. */
    suspend fun waitingEnvelopes(credential: DeviceCredential): ApiResult<List<WaitingEnvelope>> {
        val url = apiUrl(credential.server, "crypto", "envelopes") ?: return invalidServer(credential.server)
        return call(authorized(url, credential).get().build(), EnvelopesResponse.serializer()) { r ->
            r.envelopes.mapNotNull { e ->
                if (!DEVICE_ID.matches(e.from)) return@mapNotNull null
                try {
                    val decoder = java.util.Base64.getUrlDecoder()
                    WaitingEnvelope(e.id, e.from, decoder.decode(e.messageId), e.expiresAt, decoder.decode(e.body))
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        }
    }

    /** Deletes an envelope this device stored or rejected. */
    suspend fun ackEnvelope(credential: DeviceCredential, id: Long): ApiResult<Unit> {
        val url = apiUrl(credential.server, "crypto", "envelopes", id.toString()) ?: return invalidServer(credential.server)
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
            val events = r.events.sortedBy { it.seq }
            val deleted = events.filter { it.type == EVENT_DELETED }.map { it.push.id }.filter(String::isNotBlank).distinct()
            // A deleted push's earlier events carry only an empty copy of it.
            val pushes = events.filter { it.type != EVENT_DELETED && it.push.id !in deleted }
                .map { it.push.toModel() ?: return@call null }
            EventPage(pushes, r.cursor, r.hasMore, deleted)
        }
    }

    /** Reads one push. When this device is a recipient, the server records it as received here. */
    suspend fun getPush(credential: DeviceCredential, id: String): ApiResult<InboxPush> {
        val url = apiUrl(credential.server, "pushes", id) ?: return invalidServer(credential.server)
        return call(authorized(url, credential).get().build(), PushJson.serializer()) { it.toModel() }
    }

    /** Deletes [id] for every device and the server. A push already gone counts as deleted. */
    suspend fun deletePush(credential: DeviceCredential, id: String): ApiResult<Unit> {
        val url = apiUrl(credential.server, "pushes", id) ?: return invalidServer(credential.server)
        return when (val result = callNoContent(authorized(url, credential).delete().build())) {
            is ApiResult.HttpError -> if (result.status == 404) ApiResult.Success(Unit) else result
            else -> result
        }
    }

    /**
     * Deletes, for every device and the server, the pushes this device can see
     * that were sent at or before [until]. Returns how many went.
     */
    suspend fun clearPushes(credential: DeviceCredential, until: Instant): ApiResult<Int> {
        val base = apiUrl(credential.server, "pushes") ?: return invalidServer(credential.server)
        val url = base.newBuilder().addQueryParameter("until", until.toString()).build()
        return call(authorized(url, credential).delete().build(), DeletedResponse.serializer()) { it.deleted }
    }

    /** The account's other active devices, oldest first. */
    suspend fun otherDevices(credential: DeviceCredential): ApiResult<List<AccountDevice>> {
        val url = apiUrl(credential.server, "devices") ?: return invalidServer(credential.server)
        return call(authorized(url, credential).get().build(), DevicesResponse.serializer()) { r ->
            r.devices
                .filter { !it.current && it.id != credential.deviceId }
                .map { AccountDevice(it.id, it.name, it.color) }
        }
    }

    /** Sets the color every device of the account shows [deviceId] in. */
    suspend fun setDeviceColor(credential: DeviceCredential, deviceId: String, color: String): ApiResult<Unit> {
        val url = apiUrl(credential.server, "devices", deviceId, "color") ?: return invalidServer(credential.server)
        val body = jsonBody(DeviceColorRequest.serializer(), DeviceColorRequest(color))
        return callNoContent(authorized(url, credential).put(body).build())
    }

    /** How many pushes to this device it has not fetched yet. Asking fetches none of them. */
    suspend fun waitingPushes(credential: DeviceCredential): ApiResult<Int> {
        val url = apiUrl(credential.server, "devices", credential.deviceId, "waiting") ?: return invalidServer(credential.server)
        return call(authorized(url, credential).get().build(), WaitingResponse.serializer()) { it.pushes }
    }

    /** Reports this device's mirroring and SMS choices, which the server shows on its Devices tab. */
    suspend fun putDeviceSettings(credential: DeviceCredential, deviceId: String, report: DeviceSettingsReport): ApiResult<Unit> {
        val url = apiUrl(credential.server, "devices", deviceId, "settings") ?: return invalidServer(credential.server)
        val body = jsonBody(DeviceSettingsReport.serializer(), report)
        return callNoContent(authorized(url, credential).put(body).build())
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
        uploadId: String? = null,
    ): ApiResult<InboxPush> {
        val url = apiUrl(credential.server, "pushes") ?: return invalidServer(credential.server)
        val request = CreatePushRequest(
            type = when (push.type) {
                PushType.LINK -> "link"
                PushType.FILE -> "file"
                PushType.NOTE -> "note"
            },
            title = push.title,
            body = push.body,
            url = push.url.takeIf { push.type == PushType.LINK },
            deviceIds = (target as? SendTarget.Device)?.let { listOf(it.id) },
            allDevices = true.takeIf { target == SendTarget.AllDevices },
            uploadId = uploadId.takeIf { push.type == PushType.FILE },
        )
        val http = authorized(url, credential)
            .header("Idempotency-Key", idempotencyKey)
            .post(jsonBody(CreatePushRequest.serializer(), request))
            .build()
        return call(http, PushJson.serializer()) { it.toModel() }
    }

    /** Reserves room on the server for [file]; the next steps are [putUploadContent] and [completeUpload]. */
    suspend fun reserveUpload(credential: DeviceCredential, file: OutgoingFile): ApiResult<Upload> {
        val url = apiUrl(credential.server, "uploads") ?: return invalidServer(credential.server)
        val body = jsonBody(ReserveUploadRequest.serializer(), ReserveUploadRequest(file.name, file.mediaType, file.size))
        return call(authorized(url, credential).post(body).build(), UploadJson.serializer()) { it.toModel() }
    }

    /**
     * Sends the bytes of [content] to a reserved upload. A transfer that
     * breaks off can simply be sent again; the server keeps no partial
     * content.
     */
    suspend fun putUploadContent(credential: DeviceCredential, uploadId: String, content: File): ApiResult<Upload> {
        val url = apiUrl(credential.server, "uploads", uploadId, "content") ?: return invalidServer(credential.server)
        val request = authorized(url, credential)
            .header("Accept", "application/json")
            .put(content.asRequestBody(OCTET_STREAM))
            .build()
        return transfer(request) { response ->
            val body = readCapped(response, MAX_BODY_BYTES) ?: return@transfer ApiResult.InvalidResponse("response too large")
            if (!response.isSuccessful) return@transfer httpError(response.code, body)
            decode(request, UploadJson.serializer(), body) { it.toModel() }
        }
    }

    /**
     * Tells the server the upload is whole. It checks [sha256] (lowercase
     * hex) against what it received; on CHECKSUM_MISMATCH it has dropped the
     * content, and the upload must be sent again.
     */
    suspend fun completeUpload(credential: DeviceCredential, uploadId: String, sha256: String): ApiResult<Upload> {
        val url = apiUrl(credential.server, "uploads", uploadId, "completion") ?: return invalidServer(credential.server)
        val body = jsonBody(CompleteUploadRequest.serializer(), CompleteUploadRequest(sha256))
        return call(authorized(url, credential).post(body).build(), UploadJson.serializer()) { it.toModel() }
    }

    /**
     * Writes the content of [file] to [out]. It succeeds only if exactly
     * [PushFile.size] bytes with the expected checksum arrive; otherwise the
     * caller must throw away what was written.
     */
    suspend fun downloadAttachment(credential: DeviceCredential, file: PushFile, out: OutputStream): ApiResult<Unit> {
        val url = apiUrl(credential.server, "attachments", file.id, "content") ?: return invalidServer(credential.server)
        val request = authorized(url, credential).get().build()
        return transfer(request) { response ->
            if (!response.isSuccessful) {
                return@transfer httpError(response.code, readCapped(response, MAX_BODY_BYTES).orEmpty())
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val source = response.body.source()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val read = source.read(buffer)
                if (read < 0) break
                total += read
                if (total > file.size) return@transfer ApiResult.InvalidResponse("the file is larger than announced")
                digest.update(buffer, 0, read)
                out.write(buffer, 0, read)
            }
            when {
                total != file.size -> ApiResult.InvalidResponse("the download ended early")
                digest.digest().toHexString() != file.sha256 -> ApiResult.InvalidResponse("the file is damaged")
                else -> ApiResult.Success(Unit)
            }
        }
    }

    /**
     * Runs a file transfer on a client without an overall time limit, so a
     * large file on a slow line is not cut off while it still moves.
     */
    private suspend fun <T> transfer(request: Request, onResponse: (Response) -> ApiResult<T>): ApiResult<T> {
        val call = transferClient.newCall(request)
        return coroutineScope {
            // A blocked read ignores coroutine cancellation; cancelling the call unblocks it.
            val watcher = launch { try { awaitCancellation() } finally { call.cancel() } }
            try {
                withContext(Dispatchers.IO) {
                    try {
                        call.execute().use(onResponse)
                    } catch (e: IOException) {
                        ApiResult.NetworkError(e)
                    }
                }
            } finally {
                watcher.cancel()
            }
        }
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
    ): ApiResult<T> = execute(request, maxBytes) { _, body -> decode(request, serializer, body, map) }

    private fun <D, T> decode(request: Request, serializer: KSerializer<D>, body: String, map: (D) -> T?): ApiResult<T> {
        val decoded = try {
            json.decodeFromString(serializer, body)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return decoded?.let(map)?.let { ApiResult.Success(it) }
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
        const val EVENT_DELETED = "push.deleted"
        val JSON = "application/json".toMediaType()
        val OCTET_STREAM = "application/octet-stream".toMediaType()
        val DEVICE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
        val base64Url: java.util.Base64.Encoder = java.util.Base64.getUrlEncoder().withoutPadding()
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
