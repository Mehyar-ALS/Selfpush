package mby.selfpush.core.data

import java.net.SocketTimeoutException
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
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.network.SelfpushApi
import mby.selfpush.core.network.selfpushHttpClient
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val PHONE = "dev_phone"

/** POST /api/v1/pushes with the server's idempotency rules: same key and body replays, a different body is refused. */
private class FakePushServer : Dispatcher() {
    class Sent(val key: String?, val body: String)

    val requests = mutableListOf<Sent>()
    val created = linkedMapOf<String, Pair<String, String>>()
    val failures = ArrayDeque<Pair<Int, String>>()

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        val key = request.headers["Idempotency-Key"]
        val body = request.body?.utf8().orEmpty()
        requests += Sent(key, body)
        failures.removeFirstOrNull()?.let { (code, error) -> return reply(code, error) }
        if (key == null) return reply(400, """{"error":{"code":"IDEMPOTENCY_KEY_REQUIRED","message":"key"}}""")
        val existing = created[key]
        return when {
            existing == null -> {
                val id = "p${created.size + 1}"
                created[key] = id to body
                reply(201, json(id))
            }
            existing.second == body -> reply(200, json(existing.first))
            else -> reply(422, """{"error":{"code":"IDEMPOTENCY_KEY_REUSED","message":"reused"}}""")
        }
    }

    private fun json(id: String) = """{"id":"$id","type":"note","title":"","body":"hi","created_at":"2026-05-01T10:00:00Z",
        "sender":{"kind":"device","device_id":"$PHONE","device_name":"Pixel"},
        "recipients":[{"device_id":"dev_laptop","device_name":"Laptop","state":"pending","attempts":0}]}"""

    private fun reply(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()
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
        inMemoryInbox().let { (db, s) -> database = db; inbox = s }
        val client = selfpushHttpClient().newBuilder()
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (loseReply) {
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
        repository = OutboxRepository(sessions, api, inbox, scheduler, TickingClock())
    }

    @After
    fun tearDown() {
        server.close()
        database.close()
    }

    private fun engine(clock: Clock = Clock.systemUTC()) = OutboxEngine(sessions, api, inbox, clock)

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
}
