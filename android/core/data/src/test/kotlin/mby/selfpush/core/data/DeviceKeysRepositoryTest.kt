package mby.selfpush.core.data

import java.security.GeneralSecurityException
import java.util.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mby.selfpush.core.crypto.PublicKeys
import mby.selfpush.core.database.RoomInboxStore
import mby.selfpush.core.database.SelfpushDatabase
import mby.selfpush.core.model.EncryptionStatus
import mby.selfpush.core.network.SelfpushApi
import mby.selfpush.core.network.selfpushHttpClient
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DeviceKeysRepositoryTest {
    private val server = MockWebServer()
    private val keyCipher = FakeKeyCipher()
    private lateinit var store: InMemoryStore
    private lateinit var sessions: SessionRepository
    private lateinit var keys: DeviceKeysRepository
    private lateinit var database: SelfpushDatabase
    private lateinit var inbox: RoomInboxStore
    private lateinit var base: String

    @Before
    fun setUp() {
        server.start()
        base = server.url("/").toString().trimEnd('/')
        store = InMemoryStore()
        val api = SelfpushApi(selfpushHttpClient())
        inMemoryInbox().let { (db, s) -> database = db; inbox = s }
        sessions = SessionRepository(store, FakeCipher(), api, {}, inbox)
        keys = DeviceKeysRepository(store, keyCipher, sessions, api)
    }

    @After
    fun tearDown() {
        server.close()
        database.close()
    }

    private fun respond(code: Int, body: String = "") =
        server.enqueue(MockResponse.Builder().code(code).body(body).build())

    private fun error(code: String) = """{"error":{"code":"$code","message":"$code happened"}}"""

    private suspend fun enroll() {
        respond(
            201,
            """{"device":{"id":"dev_1","name":"Pixel"},"username":"mehyar","token":"ABCDEFGHIJKLMNOPQRSTUVWXYZ","token_type":"Bearer"}""",
        )
        assertEquals(EnrollResult.Success, sessions.enroll(base, "KEY", "Pixel"))
        server.takeRequest()
    }

    /** The public keys the last request sent. */
    private fun sentKeys(): PublicKeys {
        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/api/v1/devices/dev_1/crypto-keys", request.url.encodedPath)
        assertEquals("Bearer ABCDEFGHIJKLMNOPQRSTUVWXYZ", request.headers["Authorization"])
        val body = Json.parseToJsonElement(request.body?.utf8().orEmpty()).jsonObject
        assertEquals(setOf("encryption_public_key", "signing_public_key"), body.keys)
        val keys = PublicKeys.decode(
            body.getValue("encryption_public_key").jsonPrimitive.content,
            body.getValue("signing_public_key").jsonPrimitive.content,
        )
        assertNotNull(keys)
        return keys!!
    }

    @Test
    fun signedOutDoesNothing() = runTest {
        assertNull(keys.ensureRegistered())
        assertNull(keys.status.first())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun registersNewKeysOnce() = runTest {
        enroll()
        assertEquals(EncryptionStatus.PREPARING, keys.status.first())
        respond(204)

        assertEquals(EncryptionStatus.READY, keys.ensureRegistered())
        val sent = sentKeys()
        assertEquals(EncryptionStatus.READY, keys.status.first())
        assertEquals(sent, keys.registeredKeys()?.publicKeys)

        val requests = server.requestCount
        assertEquals(EncryptionStatus.READY, keys.ensureRegistered())
        assertEquals(requests, server.requestCount)
        assertEquals(1, keyCipher.sealedCount)
    }

    @Test
    fun aFailedRegistrationSendsTheSameKeysAgain() = runTest {
        enroll()
        respond(503)
        assertEquals(EncryptionStatus.PREPARING, keys.ensureRegistered())
        val first = sentKeys()
        assertNull(keys.registeredKeys())

        respond(204)
        assertEquals(EncryptionStatus.READY, keys.ensureRegistered())
        assertEquals(first, sentKeys())
    }

    @Test
    fun otherKeysOnTheServerMeanTheKeysAreLost() = runTest {
        enroll()
        respond(409, error("CRYPTO_KEYS_ALREADY_REGISTERED"))
        assertEquals(EncryptionStatus.KEYS_LOST, keys.ensureRegistered())
        sentKeys()
        assertEquals(EncryptionStatus.KEYS_LOST, keys.status.first())
        assertNull(keys.registeredKeys())

        // Lost stays lost: the phone never tries other keys under this device.
        val requests = server.requestCount
        assertEquals(EncryptionStatus.KEYS_LOST, keys.ensureRegistered())
        assertEquals(requests, server.requestCount)
    }

    @Test
    fun aServerWithSeveralAccountsIsReportedAndRetried() = runTest {
        enroll()
        respond(409, error("CRYPTO_SINGLE_ACCOUNT_REQUIRED"))
        assertEquals(EncryptionStatus.NEEDS_ONE_ACCOUNT, keys.ensureRegistered())
        val first = sentKeys()
        assertEquals(EncryptionStatus.NEEDS_ONE_ACCOUNT, keys.status.first())

        respond(204)
        assertEquals(EncryptionStatus.READY, keys.ensureRegistered())
        assertEquals(first, sentKeys())
        assertEquals(EncryptionStatus.READY, keys.status.first())
    }

    @Test
    fun aKeyInUseElsewhereIsReplacedBeforeRegistering() = runTest {
        enroll()
        respond(409, error("CRYPTO_KEY_IN_USE"))
        assertEquals(EncryptionStatus.PREPARING, keys.ensureRegistered())
        val first = sentKeys()

        respond(204)
        assertEquals(EncryptionStatus.READY, keys.ensureRegistered())
        assertNotEquals(first, sentKeys())
    }

    @Test
    fun registeredKeysThatNoLongerOpenAreLost() = runTest {
        enroll()
        respond(204)
        keys.ensureRegistered()
        sentKeys()

        keyCipher.loseAll()
        assertEquals(EncryptionStatus.KEYS_LOST, keys.ensureRegistered())
        assertEquals(EncryptionStatus.KEYS_LOST, keys.status.first())
        assertNull(keys.registeredKeys())
    }

    @Test
    fun unregisteredKeysThatNoLongerOpenAreReplaced() = runTest {
        enroll()
        respond(503)
        keys.ensureRegistered()
        val first = sentKeys()

        keyCipher.loseAll()
        respond(204)
        assertEquals(EncryptionStatus.READY, keys.ensureRegistered())
        assertNotEquals(first, sentKeys())
        assertNotNull(keys.registeredKeys())
    }

    @Test
    fun aBusyKeystoreIsRetriedWithoutLosingTheKeys() = runTest {
        enroll()
        respond(204)
        keys.ensureRegistered()
        val sent = sentKeys()

        keyCipher.busy = true
        assertEquals(EncryptionStatus.KEYSTORE_UNAVAILABLE, keys.ensureRegistered())
        assertEquals(EncryptionStatus.KEYSTORE_UNAVAILABLE, keys.status.first())

        keyCipher.busy = false
        assertEquals(EncryptionStatus.READY, keys.ensureRegistered())
        assertEquals(EncryptionStatus.READY, keys.status.first())
        assertEquals(sent, keys.registeredKeys()?.publicKeys)
    }

    @Test
    fun keysThatCantBeSealedAreNeverSent() = runTest {
        enroll()
        keyCipher.busy = true
        assertEquals(EncryptionStatus.KEYSTORE_UNAVAILABLE, keys.ensureRegistered())
        // Only the enrollment reached the server.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun removingTheDeviceDeletesTheKeys() = runTest {
        enroll()
        respond(204)
        keys.ensureRegistered()
        sentKeys()
        assertTrue(store.raw().contains("sealedKeys"))

        respond(204)
        assertEquals(RemoveResult.REMOVED, sessions.removeDevice())
        assertFalse(store.raw().contains("sealedKeys"))
        assertNull(keys.status.first())
        assertNull(keys.registeredKeys())
    }

    @Test
    fun aRevokedDeviceSignsOutInsteadOfRegistering() = runTest {
        enroll()
        respond(401, error("DEVICE_REVOKED"))
        assertNull(keys.ensureRegistered())
        sentKeys()
        assertFalse(store.raw().contains("sealedKeys"))
    }
}

/** Keeps the plaintext readable but checks the associated data, like AES-GCM would. */
internal class FakeKeyCipher : KeyCipher {
    var busy = false
    var sealedCount = 0

    /** Values sealed before this count no longer open, as after a lost wrapping key. */
    private var lostBefore = 0

    fun loseAll() {
        lostBefore = sealedCount
    }

    override fun seal(plain: ByteArray, associated: ByteArray): String {
        if (busy) throw GeneralSecurityException("busy")
        val index = sealedCount++
        return listOf(index.toString(), encoder.encodeToString(associated), encoder.encodeToString(plain)).joinToString(":")
    }

    override fun open(sealed: String, associated: ByteArray): ByteArray? {
        if (busy) throw GeneralSecurityException("busy")
        val (index, aad, plain) = sealed.split(":")
        if (index.toInt() < lostBefore) return null
        if (!decoder.decode(aad).contentEquals(associated)) return null
        return decoder.decode(plain)
    }

    private companion object {
        val encoder: Base64.Encoder = Base64.getEncoder()
        val decoder: Base64.Decoder = Base64.getDecoder()
    }
}
