package mby.selfpush.core.data

import java.io.ByteArrayInputStream
import java.io.File
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mby.selfpush.core.database.RoomInboxStore
import mby.selfpush.core.database.SelfpushDatabase
import mby.selfpush.core.model.OutboxState
import mby.selfpush.core.model.OutgoingFile
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.model.sharedFilePush
import mby.selfpush.core.network.SelfpushApi
import mby.selfpush.core.network.selfpushHttpClient
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val PHONE = "dev_phone"

/**
 * POST /api/v1/pushes with the server's idempotency rules: same key and body
 * replays, a different body is refused. Files go through the upload steps,
 * which keep the server's state rules.
 */
private class FakePushServer : Dispatcher() {
    class Sent(val key: String?, val body: String)

    class Upload(val size: Long) {
        var state = "reserved"
        var content: ByteArray? = null
        var expired = false
    }

    val requests = mutableListOf<Sent>()
    val created = linkedMapOf<String, Pair<String, String>>()
    val failures = ArrayDeque<Pair<Int, String>>()
    val uploads = linkedMapOf<String, Upload>()
    val steps = mutableListOf<String>()

    /** Failures for one step only: reserve, content, completion, or push. */
    val stepFailures = mutableMapOf<String, ArrayDeque<Pair<Int, String>>>()

    fun failNext(step: String, code: Int, error: String, message: String = error) {
        stepFailures.getOrPut(step) { ArrayDeque() } += code to """{"error":{"code":"$error","message":"$message"}}"""
    }

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        val segments = request.url.pathSegments
        val step = when {
            segments.last() == "uploads" -> "reserve"
            segments.last() == "content" -> "content"
            segments.last() == "completion" -> "completion"
            else -> "push"
        }
        steps += step
        if (step == "push") requests += Sent(request.headers["Idempotency-Key"], request.body?.utf8().orEmpty())
        failures.removeFirstOrNull()?.let { (code, error) -> return reply(code, error) }
        stepFailures[step]?.removeFirstOrNull()?.let { (code, error) -> return reply(code, error) }
        return when (step) {
            "reserve" -> reserve(request.body?.utf8().orEmpty())
            "content" -> content(segments[segments.size - 2], request.body?.toByteArray() ?: ByteArray(0))
            "completion" -> completion(segments[segments.size - 2], request.body?.utf8().orEmpty())
            else -> push(request.headers["Idempotency-Key"], request.body?.utf8().orEmpty())
        }
    }

    private fun reserve(body: String): MockResponse {
        val size = Regex(""""size":(\d+)""").find(body)!!.groupValues[1].toLong()
        val id = "u${uploads.size + 1}"
        uploads[id] = Upload(size)
        return reply(201, upload(id))
    }

    private fun content(id: String, bytes: ByteArray): MockResponse {
        val upload = uploads[id] ?: return error(404, "NOT_FOUND")
        return when {
            upload.expired -> error(410, "UPLOAD_EXPIRED")
            upload.state != "reserved" && upload.state != "uploaded" -> error(409, "UPLOAD_STATE")
            bytes.size.toLong() != upload.size -> error(400, "SIZE_MISMATCH")
            else -> {
                upload.content = bytes
                upload.state = "uploaded"
                reply(200, upload(id))
            }
        }
    }

    private fun completion(id: String, body: String): MockResponse {
        val upload = uploads[id] ?: return error(404, "NOT_FOUND")
        val sum = Regex(""""sha256":"([0-9a-f]+)"""").find(body)!!.groupValues[1]
        val actual = upload.content?.let { sha256(it) }
        return when {
            upload.expired -> error(410, "UPLOAD_EXPIRED")
            upload.state == "complete" && actual == sum -> reply(200, upload(id))
            upload.state != "uploaded" -> error(409, "UPLOAD_STATE")
            actual != sum -> {
                upload.state = "reserved"
                upload.content = null
                error(422, "CHECKSUM_MISMATCH")
            }
            else -> {
                upload.state = "complete"
                reply(200, upload(id))
            }
        }
    }

    private fun push(key: String?, body: String): MockResponse {
        if (key == null) return error(400, "IDEMPOTENCY_KEY_REQUIRED")
        val existing = created[key]
        val uploadId = Regex(""""upload_id":"([^"]+)"""").find(body)?.groupValues?.get(1)
        return when {
            existing == null -> {
                if (uploadId != null) {
                    val upload = uploads[uploadId]
                    if (upload == null || upload.expired || upload.state != "complete") return error(409, "UPLOAD_NOT_READY")
                    upload.state = "attached"
                }
                val id = "p${created.size + 1}"
                created[key] = id to body
                reply(201, json(id))
            }
            existing.second == body -> reply(200, json(existing.first))
            else -> error(422, "IDEMPOTENCY_KEY_REUSED")
        }
    }

    private fun upload(id: String) = """{"id":"$id","state":"${uploads.getValue(id).state}"}"""

    private fun json(id: String) = """{"id":"$id","type":"note","title":"","body":"hi","created_at":"2026-05-01T10:00:00Z",
        "sender":{"kind":"device","device_id":"$PHONE","device_name":"Pixel"},
        "recipients":[{"device_id":"dev_laptop","device_name":"Laptop","state":"pending","attempts":0}]}"""

    private fun error(code: Int, error: String) = reply(code, """{"error":{"code":"$error","message":"$error"}}""")

    private fun reply(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
}

/** Each reading is a second after the last, so queued sends have a definite order. */
private class TickingClock(private var now: Instant = Instant.now()) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    @Synchronized
    override fun instant(): Instant = now.also { now = now.plusSeconds(1) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OutboxEngineTest {
    private val server = MockWebServer()
    private val fake = FakePushServer()
    private val cipher = FakeCipher()
    private val store = InMemoryStore()
    private var sendsScheduled = 0

    /** The server gets the request, but its reply never reaches the phone. */
    private var loseReply = false

    /** Like [loseReply], once each, for the requests whose last path segment is listed. */
    private val loseReplyOnce = mutableSetOf<String>()

    @get:Rule
    val temp = TemporaryFolder()
    private lateinit var outboxDir: File
    private lateinit var files: OutboxFiles
    private lateinit var database: SelfpushDatabase
    private lateinit var inbox: RoomInboxStore
    private lateinit var sessions: SessionRepository
    private lateinit var api: SelfpushApi
    private lateinit var repository: OutboxRepository

    private val note = OutgoingPush(PushType.NOTE, "", "hi", null)

    @Before
    fun setUp() {
        server.dispatcher = fake
        server.start()
        outboxDir = temp.newFolder("outbox")
        files = OutboxFiles(outboxDir)
        inMemoryInbox().let { (db, s) -> database = db; inbox = s }
        val client = selfpushHttpClient().newBuilder()
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (loseReply || loseReplyOnce.remove(chain.request().url.pathSegments.last())) {
                    response.close()
                    throw SocketTimeoutException("timeout")
                }
                response
            }
            .build()
        api = SelfpushApi(client)
        sessions = SessionRepository(store, cipher, api, {}, inbox)
        val scheduler = object : InboxScheduler {
            override fun sync() = Unit

            override fun reportOpens() = Unit

            override fun sendOutbox() {
                sendsScheduled++
            }
        }
        repository = OutboxRepository(sessions, api, inbox, scheduler, files, TickingClock())
    }

    @After
    fun tearDown() {
        server.close()
        database.close()
    }

    private fun engine(clock: Clock = Clock.systemUTC()) = OutboxEngine(sessions, api, inbox, files, clock)

    private suspend fun signIn() {
        val base = server.url("/").toString().trimEnd('/')
        store.updateData {
            LocalState(session = StoredSession(base, PHONE, "Pixel", "mehyar", cipher.seal("TOKENTOKENTOKENTOKEN")))
        }
    }

    private suspend fun outbox() = inbox.observeOutbox().first()

    @Test
    fun aSendIsStoredBeforeAnythingIsUploaded() = runTest {
        signIn()

        assertTrue(repository.send(note, SendTarget.Device("dev_laptop", "Laptop")))

        val entry = outbox().single()
        assertEquals(OutboxState.PENDING, entry.state)
        assertEquals(SendTarget.Device("dev_laptop", "Laptop"), entry.target)
        assertEquals(1, sendsScheduled)
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun aLostReplyIsResentUnderTheSameKeyAndArrivesOnce() = runTest {
        signIn()
        repository.send(note, SendTarget.AllDevices)
        loseReply = true

        assertEquals(SyncOutcome.RETRY, engine().drain())
        assertEquals(OutboxState.SENDING, outbox().single().state)

        loseReply = false
        assertEquals(SyncOutcome.DONE, engine().drain())

        assertTrue(outbox().isEmpty())
        assertEquals(listOf("p1"), inbox.observeAll().first().map { it.push.id })
        assertEquals(1, fake.created.size)
        val (first, second) = fake.requests
        assertEquals(first.key, second.key)
        assertEquals(first.body, second.body)
        assertEquals("""{"type":"note","title":"","body":"hi","all_devices":true}""", first.body)
    }

    @Test
    fun serverTroubleIsRetriedWithTheSameKey() = runTest {
        signIn()
        repository.send(note, SendTarget.AllDevices)
        fake.failures += 503 to """{"error":{"code":"UNAVAILABLE","message":"down"}}"""
        fake.failures += 429 to """{"error":{"code":"RATE_LIMITED","message":"slow down"}}"""

        assertEquals(SyncOutcome.RETRY, engine().drain())
        assertEquals(SyncOutcome.RETRY, engine().drain())
        assertEquals(OutboxState.SENDING, outbox().single().state)
        assertEquals(SyncOutcome.DONE, engine().drain())

        assertTrue(outbox().isEmpty())
        assertEquals(1, fake.requests.map { it.key }.distinct().size)
    }

    @Test
    fun aRefusalStopsWithTheServersReasonUntilRetried() = runTest {
        signIn()
        repository.send(note, SendTarget.Device("dev_gone", "Old phone"))
        repository.send(OutgoingPush(PushType.NOTE, "", "second", null), SendTarget.AllDevices)
        fake.failures += 400 to """{"error":{"code":"INVALID_RECIPIENT","message":"That device was removed."}}"""

        assertEquals(SyncOutcome.DONE, engine().drain())

        // The refused send stays for the user to see; the one after it still went out.
        val refused = outbox().single()
        assertEquals(OutboxState.FAILED, refused.state)
        assertEquals("That device was removed.", refused.error)
        assertEquals(2, fake.requests.size)
        engine().drain()
        assertEquals(2, fake.requests.size)

        repository.retry(refused.key)
        assertEquals(OutboxState.PENDING, outbox().single().state)
        assertEquals(SyncOutcome.DONE, engine().drain())
        assertTrue(outbox().isEmpty())
        assertEquals(refused.key, fake.requests.last().key)
    }

    @Test
    fun aSendTooOldToResendSafelyFailsWithoutUploading() = runTest {
        signIn()
        repository.send(note, SendTarget.AllDevices)

        assertEquals(SyncOutcome.DONE, engine(Clock.offset(Clock.systemUTC(), Duration.ofDays(7))).drain())

        assertTrue(outbox().single().expired)
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun aRevokedDeviceForgetsItsUnsentPushes() = runTest {
        signIn()
        repository.send(note, SendTarget.AllDevices)
        fake.failures += 401 to """{"error":{"code":"DEVICE_REVOKED","message":"revoked"}}"""

        assertEquals(SyncOutcome.DONE, engine().drain())

        assertTrue(sessions.state.first() is SessionState.SignedOut)
        assertTrue(outbox().isEmpty())
        assertEquals(false, repository.send(note, SendTarget.AllDevices))
    }

    private suspend fun queueFile(text: String = "hello file"): OutgoingFile {
        val file = files.copy(ByteArrayInputStream(text.toByteArray()), "notes.txt", "text/plain")!!
        repository.send(sharedFilePush(file, null, null), SendTarget.AllDevices)
        return file
    }

    @Test
    fun aFileIsUploadedCheckedAndAttachedThenItsCopyIsDeleted() = runTest {
        signIn()
        val file = queueFile()

        assertEquals(SyncOutcome.DONE, engine().drain())

        assertTrue(outbox().isEmpty())
        assertEquals(listOf("reserve", "content", "completion", "push"), fake.steps)
        val upload = fake.uploads.getValue("u1")
        assertEquals("attached", upload.state)
        assertEquals("hello file", upload.content!!.decodeToString())
        val body = fake.requests.single().body
        assertTrue(body, body.contains(""""type":"file"""") && body.contains(""""upload_id":"u1""""))
        assertFalse(File(file.path).exists())
    }

    @Test
    fun lostRepliesResumeWithTheSameUploadAndSendOnce() = runTest {
        signIn()
        queueFile()
        loseReplyOnce += "content"

        assertEquals(SyncOutcome.RETRY, engine().drain())
        assertEquals("u1", outbox().single().uploadId)

        loseReplyOnce += "pushes"
        assertEquals(SyncOutcome.RETRY, engine().drain())
        assertEquals(SyncOutcome.DONE, engine().drain())

        assertTrue(outbox().isEmpty())
        assertEquals(listOf("u1"), fake.uploads.keys.toList())
        assertEquals(1, fake.created.size)
        assertEquals(1, fake.requests.map { it.body }.distinct().size)
    }

    @Test
    fun anExpiredUploadIsReservedAgain() = runTest {
        signIn()
        queueFile()
        fake.failNext("push", 503, "UNAVAILABLE")
        assertEquals(SyncOutcome.RETRY, engine().drain())
        fake.uploads.getValue("u1").expired = true

        assertEquals(SyncOutcome.DONE, engine().drain())

        assertTrue(outbox().isEmpty())
        assertEquals("attached", fake.uploads.getValue("u2").state)
        assertTrue(fake.requests.last().body.contains(""""upload_id":"u2""""))
    }

    @Test
    fun aDamagedTransferIsSentAgain() = runTest {
        signIn()
        queueFile()
        fake.failNext("completion", 422, "CHECKSUM_MISMATCH")

        assertEquals(SyncOutcome.RETRY, engine().drain())
        assertEquals(SyncOutcome.DONE, engine().drain())

        assertTrue(outbox().isEmpty())
        assertEquals(2, fake.steps.count { it == "content" })
        assertEquals(listOf("u1"), fake.uploads.keys.toList())
    }

    @Test
    fun aFileTheServerRefusesStaysUntilDiscarded() = runTest {
        signIn()
        val file = queueFile()
        fake.failNext("reserve", 413, "FILE_TOO_LARGE", "Files can be at most 100 MB")

        assertEquals(SyncOutcome.DONE, engine().drain())

        val refused = outbox().single()
        assertEquals("Files can be at most 100 MB", refused.error)
        assertTrue(File(file.path).exists())
        repository.discard(refused.key)
        assertTrue(outbox().isEmpty())
        assertFalse(File(file.path).exists())
    }

    @Test
    fun aMissingCopyFailsWithoutUploading() = runTest {
        signIn()
        val file = queueFile()
        File(file.path).delete()

        assertEquals(SyncOutcome.DONE, engine().drain())

        assertEquals(OutboxState.FAILED, outbox().single().state)
        assertTrue(fake.steps.isEmpty())
    }

    @Test
    fun strayCopiesAreDeletedOnceTheyAreOld() = runTest {
        signIn()
        val queued = File(queueFile().path)
        val stray = File(outboxDir, "stray").apply { writeText("x"); setLastModified(0) }
        val fresh = File(outboxDir, "sharing").apply { writeText("x") }
        queued.setLastModified(0)
        fake.failNext("reserve", 503, "UNAVAILABLE")

        engine().drain()

        assertFalse(stray.exists())
        assertTrue(fresh.exists())
        assertTrue(queued.exists())
    }
}