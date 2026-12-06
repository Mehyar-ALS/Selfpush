package mby.selfpush.core.data

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LockedBootTest {
    private val server = MockWebServer()
    private val requests = mutableListOf<String>()
    private var revoked = false
    private val store = InMemoryStore()
    private val cipher = FakeCipher()
    private lateinit var boot: LockedBoot

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(requests) { requests += "${request.method} ${request.url.encodedPath}" }
                if (revoked) return reply(401, """{"error":{"code":"DEVICE_REVOKED","message":"revoked"}}""")
                return when (request.url.encodedPath) {
                    "/api/v1/live" -> MockResponse.Builder().code(200).setHeader("Content-Type", "text/event-stream").body("").build()
                    "/api/v1/devices/dev_me/waiting" -> reply(200, """{"pushes":2}""")
                    else -> reply(404, """{"error":{"code":"NOT_FOUND","message":"no"}}""")
                }
            }
        }
        server.start()
        boot = LockedBoot(ApplicationProvider.getApplicationContext(), store, cipher, SelfpushApi(selfpushHttpClient()))
    }

    @After
    fun tearDown() = server.close()

    private fun reply(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    private suspend fun signIn() {
        val base = server.url("/").toString().trimEnd('/')
        store.updateData { LocalState(session = StoredSession(base, "dev_me", "Pixel", "mehyar", cipher.seal("TOKENTOKENTOKENTOKEN"))) }
    }

    @Test
    fun theCopyIsKeptOnlyWhileSignedInAndTheConnectionDelivers() = runTest {
        val needed = MutableStateFlow<Boolean?>(null)
        val follower = launch { boot.follow(needed) }
        signIn()
        yield()
        assertFalse("nothing is decided while the connection state loads", boot.kept())

        needed.value = true
        waitFor { boot.kept() }

        needed.value = false
        waitFor { !boot.kept() }

        needed.value = true
        waitFor { boot.kept() }
        store.updateData { it.copy(session = null) }
        waitFor { !boot.kept() }
        follower.cancel()
    }

    @Test
    fun watchingCountsWaitingPushesWithoutFetchingAny() = runTest {
        val needed = MutableStateFlow<Boolean?>(true)
        val follower = launch { boot.follow(needed) }
        signIn()
        waitFor { boot.kept() }
        follower.cancel()

        val counted = CompletableDeferred<Int>()
        val watcher = launch { boot.watch { counted.complete(it) } }
        assertEquals(2, withContext(Dispatchers.Default) { withTimeout(10_000) { counted.await() } })
        watcher.cancel()
        synchronized(requests) {
            assertTrue(requests.toString(), requests.all { it == "GET /api/v1/live" || it == "GET /api/v1/devices/dev_me/waiting" })
        }
    }

    @Test
    fun watchingStopsWhenTheCredentialIsRefused() = runTest {
        val needed = MutableStateFlow<Boolean?>(true)
        val follower = launch { boot.follow(needed) }
        signIn()
        waitFor { boot.kept() }
        follower.cancel()
        revoked = true

        withContext(Dispatchers.Default) {
            withTimeout(10_000) { boot.watch { error("nothing waits for a revoked phone") } }
        }
    }

    /** Real time: the file and the network work on their own threads. */
    private suspend fun waitFor(condition: suspend () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(10_000) {
            while (!condition()) delay(10)
        }
    }
}
