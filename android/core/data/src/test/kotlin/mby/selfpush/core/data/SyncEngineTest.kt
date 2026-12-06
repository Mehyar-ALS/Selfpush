package mby.selfpush.core.data

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mby.selfpush.core.database.RoomInboxStore
import mby.selfpush.core.database.SelfpushDatabase
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.model.SignOutReason
import mby.selfpush.core.network.SelfpushApi
import mby.selfpush.core.network.selfpushHttpClient
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val ME = "dev_me"

/** Just enough of the Selfpush inbox API to sync against, with the same paging and cursor rules. */
private class FakeInboxServer : Dispatcher() {
    class Push(val id: String, val created: Int, val toMe: Boolean) {
        var fetched = false
        var deleted = false
        val createdAt: Instant get() = Instant.parse("2026-05-01T00:00:00Z").plusSeconds(created * 60L)
    }

    val pushes = mutableListOf<Push>()
    private val events = mutableListOf<Triple<Long, Push, String>>()
    var seq = 0L
        private set
    var expiredBelow = 0L
    var down = false
    var revoked = false
    val gone = mutableSetOf<String>()
    val requests = mutableListOf<String>()
    val settingsBodies = mutableListOf<String>()
    val clears = mutableListOf<String>()

    @Synchronized
    fun add(id: String, toMe: Boolean = true): Push {
        val push = Push(id, pushes.size, toMe)
        pushes += push
        event(push)
        return push
    }

    private fun event(push: Push, type: String = "push.updated") {
        events += Triple(++seq, push, type)
    }

    @Synchronized
    fun deleteOnServer(id: String) = delete(pushes.first { it.id == id })

    private fun delete(push: Push) {
        push.deleted = true
        event(push, "push.deleted")
    }

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        val url = request.url
        requests += "${request.method} ${url.encodedPath}"
        if (down) return reply(503, """{"error":{"code":"UNAVAILABLE","message":"down"}}""")
        if (revoked) return reply(401, """{"error":{"code":"DEVICE_REVOKED","message":"revoked"}}""")
        val path = url.pathSegments.drop(2)
        return when {
            request.method == "GET" && path == listOf("pushes") -> {
                val limit = url.queryParameter("limit")!!.toInt()
                val newest = pushes.filter { !it.deleted }.sortedByDescending { it.created }
                val before = url.queryParameter("before")
                val start = if (before == null) 0 else newest.indexOfFirst { it.id == before } + 1
                val page = newest.drop(start).take(limit)
                reply(200, """{"pushes":[${page.joinToString(",") { json(it) }}],"cursor":$seq,"has_more":${start + limit < newest.size}}""")
            }
            request.method == "GET" && path == listOf("events") -> {
                val cursor = url.queryParameter("cursor")!!.toLong()
                if (cursor < expiredBelow) return reply(410, """{"error":{"code":"CURSOR_EXPIRED","message":"reload"}}""")
                val page = events.filter { it.first > cursor }.take(100)
                val next = page.lastOrNull()?.first ?: cursor
                // Like the server, every event of a deleted push says so and carries an empty note.
                val body = page.joinToString(",") { (s, p, _) ->
                    if (p.deleted) {
                        """{"seq":$s,"type":"push.deleted","push":{"id":"${p.id}","type":"note","title":"","body":"",
                            "created_at":"2026-05-01T00:00:00Z","sender":{"kind":"web"},"recipients":[]}}"""
                    } else {
                        """{"seq":$s,"type":"push.updated","push":${json(p)}}"""
                    }
                }
                reply(200, """{"events":[$body],"cursor":$next,"has_more":${events.any { it.first > next }}}""")
            }
            path.size == 2 && path[0] == "pushes" && request.method == "DELETE" -> {
                find(path[1])?.let(::delete) ?: return notFound()
                MockResponse.Builder().code(204).build()
            }
            path == listOf("pushes") && request.method == "DELETE" -> {
                val until = Instant.parse(url.queryParameter("until")!!)
                clears += until.toString()
                val gone = pushes.filter { !it.deleted && !it.createdAt.isAfter(until) }
                gone.forEach(::delete)
                reply(200, """{"deleted":${gone.size}}""")
            }
            path.size == 2 && path[0] == "pushes" && request.method == "GET" -> {
                val push = find(path[1]) ?: return notFound()
                if (push.toMe && !push.fetched) {
                    push.fetched = true
                    event(push)
                }
                reply(200, json(push))
            }
            request.method == "PUT" && path == listOf("devices", ME, "settings") -> {
                settingsBodies += request.body!!.utf8()
                MockResponse.Builder().code(204).build()
            }
            else -> notFound()
        }
    }

    private fun find(id: String) = pushes.firstOrNull { it.id == id && it.id !in gone && !it.deleted }

    private fun notFound() = reply(404, """{"error":{"code":"NOT_FOUND","message":"no"}}""")

    private fun reply(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    private fun json(p: Push): String {
        val device = if (p.toMe) ME else "dev_other"
        val fetched = if (p.fetched) "\"2026-05-01T10:00:02Z\"" else "null"
        val minute = (p.created % 60).toString().padStart(2, '0')
        val hour = (p.created / 60).toString().padStart(2, '0')
        check(p.createdAt == Instant.parse("2026-05-01T$hour:$minute:00Z"))
        return """{"id":"${p.id}","type":"note","title":"T ${p.id}","body":"B","created_at":"2026-05-01T$hour:$minute:00Z",
            "sender":{"kind":"web"},
            "recipients":[{"device_id":"$device","device_name":"D","state":"sent","attempts":1,"sent_at":null,
            "fetched_at":$fetched,"last_error":null}]}"""
    }
}

private class RecordingNotifier : IncomingNotifier {
    val notified = mutableListOf<String>()
    val cancelled = mutableListOf<String>()

    override fun notify(push: InboxPush) {
        notified += push.id
    }

    override fun cancel(pushId: String) {
        cancelled += pushId
    }
}

private class SettableClock(var now: Instant = Instant.parse("2026-05-02T10:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = now
}

private class RecordingScheduler : InboxScheduler {
    var syncs = 0
    val later = mutableListOf<Duration>()

    override fun sync() {
        syncs++
    }

    override fun syncAfter(delay: Duration) {
        later += delay
    }

    override fun sendOutbox() = Unit
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SyncEngineTest {
    private val clock = SettableClock()
    private val scheduler = RecordingScheduler()
    private val server = MockWebServer()
    private val fake = FakeInboxServer()
    private val notifier = RecordingNotifier()
    private var settingsReported = 0
    private val cipher = FakeCipher()
    private val store = InMemoryStore()
    private var targetsRefreshed = 0
    private lateinit var database: SelfpushDatabase
    private lateinit var inbox: RoomInboxStore
    private lateinit var sessions: SessionRepository
    private lateinit var engine: SyncEngine
    private lateinit var repository: InboxRepository

    @Before
    fun setUp() {
        server.dispatcher = fake
        server.start()
        inMemoryInbox().let { (db, s) -> database = db; inbox = s }
        val api = SelfpushApi(selfpushHttpClient())
        sessions = SessionRepository(store, cipher, api, {}, inbox)
        engine = SyncEngine(sessions, api, inbox, notifier, object : ShareTargets {
            override suspend fun refresh() {
                targetsRefreshed++
            }
        }, object : KeyRegistration {
            override suspend fun ensureRegistered() = null
        }, object : DeviceTrust {
            override suspend fun refresh() = Unit
        }, object : EnvelopeReceiver {
            override suspend fun receive() = Unit
        }, object : SettingsReport {
            override suspend fun report() {
                settingsReported++
            }
        }, clock)
        repository = InboxRepository(sessions, inbox, engine, notifier, scheduler, clock)
    }

    @After
    fun tearDown() {
        server.close()
        database.close()
    }

    private suspend fun signIn() {
        val base = server.url("/").toString().trimEnd('/')
        store.updateData {
            LocalState(session = StoredSession(base, ME, "Pixel", "mehyar", cipher.seal("TOKENTOKENTOKENTOKEN")))
        }
    }

    private suspend fun ids() = inbox.observeAll().first().map { it.push.id }

    @Test
    fun theFirstSyncLoadsEveryPageAndAnnouncesOnlyPushesForThisDevice() = runTest {
        signIn()
        repeat(150) { fake.add("p$it", toMe = it % 50 == 0) }

        assertEquals(SyncOutcome.DONE, engine.sync())
        assertEquals(1, targetsRefreshed)
        assertEquals(1, settingsReported)

        assertEquals(150, ids().size)
        assertEquals("p149", ids().first())
        assertEquals(listOf("p0", "p50", "p100"), notifier.notified)
        // Reading each one tells the sender it arrived.
        assertEquals(3, fake.requests.count { it.matches(Regex("GET /api/v1/pushes/p\\d+")) })
        assertTrue(fake.pushes.filter { it.toMe }.all { it.fetched })
    }

    @Test
    fun settingsAreReportedOnceUntilTheyChange() = runTest {
        val reporter = DeviceSettingsReporter(store, sessions, SelfpushApi(selfpushHttpClient()))
        reporter.report()
        assertEquals(emptyList<String>(), fake.settingsBodies)

        signIn()
        store.updateData { it.copy(mirror = it.mirror.copy(sendEnabled = true, allowedPackages = setOf("a", "b"))) }
        reporter.report()
        reporter.report()
        assertEquals(
            listOf("""{"mirror":true,"mirror_apps":2,"receive_mirrored":false,"share_sms":false}"""),
            fake.settingsBodies,
        )

        // Offline: nothing is recorded as sent, so the next report tries again.
        store.updateData { it.copy(sms = it.sms.copy(shareEnabled = true)) }
        fake.down = true
        reporter.report()
        fake.down = false
        reporter.report()
        assertEquals("""{"mirror":true,"mirror_apps":2,"receive_mirrored":false,"share_sms":true}""", fake.settingsBodies.last())
        assertEquals(2, fake.settingsBodies.size)
    }

    @Test
    fun aPushDeletedElsewhereLeavesThisPhone() = runTest {
        signIn()
        fake.add("p1")
        fake.add("p2")
        engine.sync()

        fake.deleteOnServer("p1")
        // Sent and deleted before this phone looked: it never shows up or notifies.
        fake.add("p3")
        fake.deleteOnServer("p3")
        fake.add("p4")
        engine.sync()

        assertEquals(listOf("p4", "p2"), ids())
        assertTrue("p3" !in notifier.notified)
    }

    @Test
    fun swipingRightRemovesAPushFromThisPhoneOnly() = runTest {
        signIn()
        fake.add("p1")
        fake.add("p2")
        engine.sync()

        repository.removeHere("p1")
        assertEquals(listOf("p2"), ids())
        assertTrue("p1" in notifier.cancelled)
        engine.sync()
        // Not even a full reload brings it back, and the server kept it.
        fake.expiredBelow = fake.seq + 1
        fake.add("p3")
        fake.expiredBelow = fake.seq
        engine.sync()
        assertEquals(listOf("p3", "p2"), ids())
        assertTrue(fake.requests.none { it.startsWith("DELETE") })

        repository.undo("p1")
        assertEquals(listOf("p3", "p2", "p1"), ids())
    }

    @Test
    fun swipingLeftDeletesEverywhereOnceTheUndoTimeHasPassed() = runTest {
        signIn()
        fake.add("p1")
        fake.add("p2")
        engine.sync()

        repository.deleteEverywhere("p1")
        assertEquals(listOf("p2"), ids())
        assertEquals(listOf(InboxRepository.UNDO_TIME), scheduler.later)

        // A sync while it can still be undone does not delete it yet.
        engine.sync()
        assertTrue(fake.requests.none { it == "DELETE /api/v1/pushes/p1" })

        clock.now = clock.now.plus(InboxRepository.UNDO_TIME)
        engine.sync()
        assertEquals(1, fake.requests.count { it == "DELETE /api/v1/pushes/p1" })
        assertTrue(fake.pushes.first { it.id == "p1" }.deleted)
        // The deletion event removed it here for good: undo has nothing left to restore.
        repository.undo("p1")
        assertEquals(listOf("p2"), ids())
        engine.sync()
        assertEquals(1, fake.requests.count { it == "DELETE /api/v1/pushes/p1" })
    }

    @Test
    fun undoKeepsAPushThatWasGoingToBeDeletedEverywhere() = runTest {
        signIn()
        fake.add("p1")
        engine.sync()

        repository.deleteEverywhere("p1")
        repository.undo("p1")
        clock.now = clock.now.plus(InboxRepository.UNDO_TIME.multipliedBy(2))
        engine.sync()

        assertEquals(listOf("p1"), ids())
        assertTrue(fake.requests.none { it.startsWith("DELETE") })
    }

    @Test
    fun aDeleteThatCannotReachTheServerWaitsForTheNextSync() = runTest {
        signIn()
        fake.add("p1")
        engine.sync()
        repository.deleteEverywhere("p1")
        clock.now = clock.now.plus(InboxRepository.UNDO_TIME)

        fake.down = true
        assertEquals(SyncOutcome.RETRY, engine.sync())
        fake.down = false
        engine.sync()

        assertTrue(fake.pushes.single().deleted)
        assertEquals(emptyList<String>(), ids())
    }

    @Test
    fun clearingThisPhoneHidesTodaysInboxButNotWhatComesNext() = runTest {
        signIn()
        fake.add("p1")
        fake.add("p2")
        engine.sync()

        repository.clearHere()
        assertEquals(emptyList<String>(), ids())
        fake.add("p3")
        engine.sync()

        assertEquals(listOf("p3"), ids())
        assertTrue(fake.pushes.none { it.deleted })
    }

    @Test
    fun clearingEverywhereAsksTheServerUpToTheNewestPushShown() = runTest {
        signIn()
        fake.add("p1")
        fake.add("p2")
        engine.sync()

        repository.clearEverywhere()
        assertEquals(emptyList<String>(), ids())
        assertEquals(1, scheduler.syncs)
        engine.sync()

        assertEquals(listOf(fake.pushes.last().createdAt.toString()), fake.clears)
        assertTrue(fake.pushes.all { it.deleted })
        // Sent once; the next sync does not repeat it.
        engine.sync()
        assertEquals(1, fake.clears.size)
    }

    @Test
    fun repeatedSyncsAnnounceEachPushOnce() = runTest {
        signIn()
        fake.add("p1")
        engine.sync()
        fake.add("p2")

        engine.sync()
        engine.sync()

        assertEquals(listOf("p1", "p2"), notifier.notified)
        assertEquals(listOf("p2", "p1"), ids())
        assertNotNull(inbox.observe("p2").first()!!.push.recipient(ME)!!.fetchedAt)
    }

    @Test
    fun anExpiredCursorReloadsTheList() = runTest {
        signIn()
        fake.add("p1")
        engine.sync()
        fake.add("p2")
        fake.expiredBelow = fake.seq

        assertEquals(SyncOutcome.DONE, engine.sync())

        assertEquals(listOf("p2", "p1"), ids())
        assertEquals(listOf("p1", "p2"), notifier.notified)
    }

    @Test
    fun anUnreachableServerRetriesAndTheNextSyncCatchesUp() = runTest {
        signIn()
        fake.add("p1")
        fake.down = true

        assertEquals(SyncOutcome.RETRY, engine.sync())
        assertEquals(emptyList<String>(), notifier.notified)

        fake.down = false
        assertEquals(SyncOutcome.DONE, engine.sync())
        assertEquals(listOf("p1"), notifier.notified)
    }

    @Test
    fun aPushThatIsGoneOnTheServerIsDroppedHere() = runTest {
        signIn()
        fake.add("p1")
        fake.add("p2")
        fake.gone += "p1"

        assertEquals(SyncOutcome.DONE, engine.sync())

        assertEquals(listOf("p2"), ids())
    }

    @Test
    fun seeingAPushClearsItsNotificationWithoutTellingTheServer() = runTest {
        signIn()
        fake.add("p1")
        engine.sync()
        val requests = server.requestCount

        repository.markSeen("p1")

        assertEquals(listOf("p1"), notifier.cancelled)
        assertEquals(emptyList<InboxPush>(), inbox.toNotify(ME))
        assertEquals(requests, server.requestCount)
    }

    @Test
    fun aRevocationDuringSyncSignsOutAndEmptiesTheInbox() = runTest {
        signIn()
        fake.add("p1")
        engine.sync()
        fake.revoked = true

        assertEquals(SyncOutcome.DONE, engine.sync())

        assertEquals(SessionState.SignedOut(SignOutReason.REVOKED), sessions.state.first())
        assertEquals(emptyList<String>(), ids())
        assertNull(inbox.cursor())
    }

    @Test
    fun nothingHappensWhenSignedOut() = runTest {
        assertEquals(SyncOutcome.DONE, engine.sync())
        assertEquals(0, server.requestCount)
    }
}
