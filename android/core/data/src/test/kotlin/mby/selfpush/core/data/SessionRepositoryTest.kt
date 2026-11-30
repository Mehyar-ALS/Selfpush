package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import mby.selfpush.core.model.PushProblem
import mby.selfpush.core.model.Session
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.model.SignOutReason
import mby.selfpush.core.network.SelfpushApi
import mby.selfpush.core.network.selfpushHttpClient
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Keeps the state as serialized bytes so every write goes through [LocalStateSerializer].
 * The file-backed DataStore can't be used here: its Android build renames with
 * File.renameTo, which fails on Windows hosts once the target file exists.
 */
private class InMemoryStore : DataStore<LocalState> {
    private val mutex = Mutex()
    private val bytes = MutableStateFlow(encode(LocalStateSerializer.defaultValue))

    override val data: Flow<LocalState> = bytes.map(::decode)

    fun raw() = bytes.value.decodeToString()

    override suspend fun updateData(transform: suspend (t: LocalState) -> LocalState): LocalState =
        mutex.withLock {
            val updated = transform(decode(bytes.value))
            bytes.value = encode(updated)
            updated
        }

    private fun decode(value: ByteArray) =
        runBlocking { LocalStateSerializer.readFrom(ByteArrayInputStream(value)) }

    private fun encode(value: LocalState) = ByteArrayOutputStream()
        .also { runBlocking { LocalStateSerializer.writeTo(value, it) } }
        .toByteArray()
}

class SessionRepositoryTest {
    private val server = MockWebServer()
    private val cipher = FakeCipher()
    private var scheduled = 0
    private lateinit var store: InMemoryStore
    private lateinit var sessions: SessionRepository
    private lateinit var push: PushRepository
    private lateinit var base: String

    private val token = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"

    @Before
    fun setUp() {
        server.start()
        base = server.url("/").toString().trimEnd('/')
        store = InMemoryStore()
        val api = SelfpushApi(selfpushHttpClient())
        val scheduler = PushEndpointScheduler { scheduled++ }
        sessions = SessionRepository(store, cipher, api, scheduler)
        push = PushRepository(store, sessions, api, scheduler)
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun respond(code: Int, body: String = "") =
        server.enqueue(MockResponse.Builder().code(code).body(body).build())

    private fun error(code: String) = """{"error":{"code":"$code","message":"$code happened"}}"""

    private suspend fun enroll() {
        respond(
            201,
            """{"device":{"id":"dev_1","name":"Pixel"},"username":"mehyar","token":"$token","token_type":"Bearer"}""",
        )
        assertEquals(EnrollResult.Success, sessions.enroll(base, "KEY", "Pixel"))
        server.takeRequest()
    }

    private suspend fun state() = sessions.state.first()

    @Test
    fun enrollStoresTheSessionWithASealedCredential() = runTest {
        enroll()

        assertEquals(SessionState.SignedIn(Session(base, "dev_1", "Pixel", "mehyar"), false), state())
        val stored = store.data.first().session!!
        assertEquals(cipher.seal(token), stored.sealedToken)
        assertFalse(store.raw().contains(token))
    }

    @Test
    fun aKeyThatEnrolledIsRememberedOnlyAsAHash() = runTest {
        assertFalse(sessions.wasKeyUsed("KEY"))

        enroll()

        assertTrue(sessions.wasKeyUsed("KEY"))
        assertFalse(sessions.wasKeyUsed("OTHERKEY"))
        assertFalse(store.raw().contains("\"KEY\""))
    }

    @Test
    fun anExpiredKeyLeavesTheAppSignedOut() = runTest {
        respond(410, error("ENROLLMENT_EXPIRED"))

        val result = sessions.enroll(base, "KEY", "Pixel")

        assertEquals(EnrollResult.Failed(EnrollFailure.KEY_EXPIRED, "ENROLLMENT_EXPIRED happened"), result)
        assertEquals(SessionState.SignedOut(null), state())
    }

    @Test
    fun aRevokedCredentialSignsOutAndForgetsTheKey() = runTest {
        enroll()
        respond(401, error("DEVICE_REVOKED"))

        assertEquals(RefreshResult.SIGNED_OUT, sessions.refresh())

        assertEquals(SessionState.SignedOut(SignOutReason.REVOKED), state())
        assertNull(store.data.first().session)
        assertTrue(cipher.forgotten)
        assertEquals("Bearer $token", server.takeRequest().headers["Authorization"])
    }

    @Test
    fun aRevocationNoticedByThePushWorkerSignsOutToo() = runTest {
        enroll()
        push.onNewEndpoint("https://push.example/up/1")
        respond(401, error("UNAUTHENTICATED"))

        assertEquals(SyncOutcome.DONE, push.syncEndpoint())

        assertEquals(SessionState.SignedOut(SignOutReason.REVOKED), state())
    }

    @Test
    fun aForeign401KeepsTheSession() = runTest {
        enroll()
        respond(401, "<html>Sign in to the proxy</html>")

        assertEquals(RefreshResult.UNAVAILABLE, sessions.refresh())

        assertTrue(state() is SessionState.SignedIn)
        assertFalse(cipher.forgotten)
    }

    @Test
    fun aDisabledAccountKeepsTheCredential() = runTest {
        enroll()
        respond(403, error("ACCOUNT_DISABLED"))
        respond(200, """{"username":"mehyar","device":{"id":"dev_1","name":"Pixel 9"}}""")

        assertEquals(RefreshResult.ACCOUNT_DISABLED, sessions.refresh())
        assertEquals(true, (state() as SessionState.SignedIn).accountDisabled)

        assertEquals(RefreshResult.OK, sessions.refresh())
        assertEquals(SessionState.SignedIn(Session(base, "dev_1", "Pixel 9", "mehyar"), false), state())
    }

    @Test
    fun anUnreadableCredentialSignsOut() = runTest {
        enroll()
        cipher.broken = true

        assertEquals(RefreshResult.SIGNED_OUT, sessions.refresh())

        assertEquals(SessionState.SignedOut(SignOutReason.CREDENTIAL_LOST), state())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun removingTheDeviceRevokesItOnTheServer() = runTest {
        enroll()
        respond(204)

        assertEquals(RemoveResult.REMOVED, sessions.removeDevice())

        assertEquals("DELETE /api/v1/devices/dev_1", server.takeRequest().let { "${it.method} ${it.url.encodedPath}" })
        assertEquals(SessionState.SignedOut(SignOutReason.REMOVED), state())
    }

    @Test
    fun removingTheDeviceOfflineKeepsTheSession() = runTest {
        enroll()
        respond(503)

        assertEquals(RemoveResult.UNAVAILABLE, sessions.removeDevice())

        assertTrue(state() is SessionState.SignedIn)
    }

    @Test
    fun syncSendsTheEndpointAndRecordsTheConfirmation() = runTest {
        enroll()
        push.onNewEndpoint("https://push.example/up/1")
        respond(204)

        assertEquals(SyncOutcome.DONE, push.syncEndpoint())

        val request = server.takeRequest()
        assertEquals("PUT /api/v1/devices/dev_1/push-endpoint", "${request.method} ${request.url.encodedPath}")
        assertTrue(push.status.first().registeredWithServer)
    }

    @Test
    fun syncRemovesTheServerEndpointWhenTheDistributorDropsIt() = runTest {
        enroll()
        push.onEndpointRemoved()
        respond(204)

        assertEquals(SyncOutcome.DONE, push.syncEndpoint())

        assertEquals("DELETE", server.takeRequest().method)
    }

    @Test
    fun syncRetriesServerErrorsAndReportsRejectedEndpoints() = runTest {
        enroll()
        push.onNewEndpoint("http://10.0.0.5/up/1")
        respond(502)
        respond(400, """{"error":{"code":"INVALID_PUSH_ENDPOINT","message":"Endpoint must be public HTTPS"}}""")

        assertEquals(SyncOutcome.RETRY, push.syncEndpoint())
        assertEquals(SyncOutcome.FAILED, push.syncEndpoint())

        val status = push.status.first()
        assertFalse(status.registeredWithServer)
        assertEquals(PushProblem.EndpointRejected("Endpoint must be public HTTPS"), status.problem)
    }

    @Test
    fun syncDoesNothingWhenSignedOut() = runTest {
        push.onNewEndpoint("https://push.example/up/1")

        assertEquals(SyncOutcome.DONE, push.syncEndpoint())

        assertEquals(0, server.requestCount)
    }

    @Test
    fun aNewEnrollmentSendsAnExistingEndpoint() = runTest {
        push.onNewEndpoint("https://push.example/up/1")
        val before = scheduled

        enroll()

        assertEquals(before + 1, scheduled)
    }

    private class FakeCipher : TokenCipher {
        var broken = false
        var forgotten = false

        override fun seal(token: String) = "sealed:" + token.reversed()

        override fun open(sealed: String) =
            if (broken) null else sealed.removePrefix("sealed:").reversed()

        override fun forget() {
            forgotten = true
        }
    }
}
