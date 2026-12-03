package mby.selfpush.core.data

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mby.selfpush.core.crypto.DeviceKeys
import mby.selfpush.core.crypto.Pairing
import mby.selfpush.core.crypto.PairingIdentity
import mby.selfpush.core.crypto.PairingResult
import mby.selfpush.core.crypto.PublicKeys
import mby.selfpush.core.database.SelfpushDatabase
import mby.selfpush.core.model.EncryptionPeer
import mby.selfpush.core.model.EncryptionStatus
import mby.selfpush.core.model.PeerState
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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PairingRepositoryTest {
    private val server = MockWebServer()
    private val instance = "instance-1"
    private val now = Instant.parse("2026-12-03T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    /** The other phone, played by the crypto module directly. */
    private val peerKeys = DeviceKeys.generate()
    private val peer = PairingIdentity(instance, "mehyar", "dev_b", peerKeys)

    private var myKeys: PublicKeys? = null
    private var rosterError: String? = null
    private val roster = linkedMapOf<String, Pair<String, PublicKeys?>>(
        "dev_b" to ("Tablet" to peerKeys.publicKeys),
        "dev_c" to ("Laptop" to null),
    )

    private lateinit var store: InMemoryStore
    private lateinit var sessions: SessionRepository
    private lateinit var deviceKeys: DeviceKeysRepository
    private lateinit var pairing: PairingRepository
    private lateinit var database: SelfpushDatabase

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handle(request)
        }
        server.start()
        store = InMemoryStore()
        val api = SelfpushApi(selfpushHttpClient())
        val inbox = inMemoryInbox().let { (db, s) -> database = db; s }
        sessions = SessionRepository(store, FakeCipher(), api, {}, inbox)
        deviceKeys = DeviceKeysRepository(store, FakeKeyCipher(), sessions, api)
        pairing = PairingRepository(store, sessions, api, deviceKeys, clock)
    }

    @After
    fun tearDown() {
        server.close()
        database.close()
    }

    private fun handle(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        return when {
            path == "/api/v1/enrollments/exchange" -> reply(
                201,
                """{"device":{"id":"dev_a","name":"Pixel"},"username":"mehyar","token":"ABCDEFGHIJKLMNOPQRSTUVWXYZ","token_type":"Bearer"}""",
            )
            path == "/api/v1/devices/dev_a/crypto-keys" -> {
                val body = Json.parseToJsonElement(request.body?.utf8().orEmpty()).jsonObject
                myKeys = PublicKeys.decode(
                    body.getValue("encryption_public_key").jsonPrimitive.content,
                    body.getValue("signing_public_key").jsonPrimitive.content,
                )
                reply(204, "")
            }
            path == "/api/v1/crypto/roster" -> rosterError?.let { reply(409, """{"error":{"code":"$it","message":"no"}}""") }
                ?: reply(200, rosterJson())
            path == "/api/v1/devices/dev_a" -> reply(204, "")
            else -> reply(404, "")
        }
    }

    private fun rosterJson(): String {
        val devices = (listOf("dev_a" to ("Pixel" to myKeys)) + roster.toList()).joinToString(",") { (id, value) ->
            val (name, keys) = value
            val keyFields = keys?.let {
                ""","encryption_public_key":"${it.encodedEncryption}","signing_public_key":"${it.encodedSigning}""""
            }.orEmpty()
            """{"id":"$id","name":"$name","created_at":"2026-12-01T00:00:00Z","crypto_ready":${keys != null}$keyFields}"""
        }
        return """{"server_instance_id":"$instance","devices":[$devices]}"""
    }

    private fun reply(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    private suspend fun enrollAndRegister() {
        val base = server.url("/").toString().trimEnd('/')
        assertEquals(EnrollResult.Success, sessions.enroll(base, "KEY", "Pixel"))
        assertEquals(EncryptionStatus.READY, deviceKeys.ensureRegistered())
    }

    private fun me() = PairingIdentity(instance, "mehyar", "dev_a", DeviceKeys.generate())

    private fun <T> PairingOutcome<T>.value(): T = when (this) {
        is PairingOutcome.Success -> value
        is PairingOutcome.Failed -> fail("failed: $error") as Nothing
    }

    private fun PairingOutcome<*>.error() = (this as? PairingOutcome.Failed)?.error

    private fun rosterKeysFor(id: String): PublicKeys? = if (id == "dev_a") myKeys else roster[id]?.second

    private suspend fun peers() = pairing.peers().value()

    @Test
    fun peersShowWhoCanBePaired() = runTest {
        enrollAndRegister()
        assertEquals(
            listOf(
                EncryptionPeer("dev_b", "Tablet", PeerState.UNPAIRED),
                EncryptionPeer("dev_c", "Laptop", PeerState.NOT_READY),
            ),
            peers(),
        )
        assertEquals(PairingError.PEER_UNAVAILABLE, pairing.startOffer("dev_c").error())
        assertEquals(PairingError.PEER_UNAVAILABLE, pairing.startOffer("dev_a").error())
    }

    @Test
    fun thisPhoneOffersAndPinsThePeer() = runTest {
        enrollAndRegister()
        val offer = pairing.startOffer("dev_b").value()
        assertEquals("Tablet", offer.peerName)

        val answer = when (val r = Pairing.answer(peer, offer.qrText, ::rosterKeysFor, now.epochSecond)) {
            is PairingResult.Success -> r.value
            is PairingResult.Failure -> fail("answer failed: ${r.reason}") as Nothing
        }
        val check = pairing.finish(offer, answer.qrText).value()
        assertEquals(answer.words, check.words)
        assertEquals(null, check.replyQrText)

        pairing.confirm(check).value()
        assertEquals(PeerState.PAIRED, peers().first { it.deviceId == "dev_b" }.state)
        assertTrue(store.raw().contains("pairedDevices"))
    }

    @Test
    fun thisPhoneAnswersAndPinsThePeer() = runTest {
        enrollAndRegister()
        val offer = Pairing.offer(peer, "dev_a", myKeys!!, now.epochSecond)

        val check = pairing.answer(offer.qrText).value()
        val reply = check.replyQrText!!
        val done = when (val r = Pairing.finish(offer, reply, now.epochSecond)) {
            is PairingResult.Success -> r.value
            is PairingResult.Failure -> fail("finish failed: ${r.reason}") as Nothing
        }
        assertEquals(done.words, check.words)
        assertEquals("Tablet", check.peerName)

        pairing.confirm(check).value()
        assertEquals(PeerState.PAIRED, peers().first { it.deviceId == "dev_b" }.state)
    }

    @Test
    fun confirmingChecksTheRosterAgain() = runTest {
        enrollAndRegister()
        val check = pairing.answer(Pairing.offer(peer, "dev_a", myKeys!!, now.epochSecond).qrText).value()

        roster["dev_b"] = "Tablet" to DeviceKeys.generate().publicKeys
        assertEquals(PairingError.KEYS_DIFFER, pairing.confirm(check).error())
        roster.remove("dev_b")
        assertEquals(PairingError.PEER_UNAVAILABLE, pairing.confirm(check).error())
        assertFalse(store.raw().contains("pairedDevices"))
    }

    @Test
    fun changedKeysAreNeverTrustedAgain() = runTest {
        enrollAndRegister()
        pairing.confirm(pairing.answer(Pairing.offer(peer, "dev_a", myKeys!!, now.epochSecond).qrText).value()).value()

        val replaced = PairingIdentity(instance, "mehyar", "dev_b", DeviceKeys.generate())
        roster["dev_b"] = "Tablet" to replaced.keys.publicKeys
        assertEquals(PeerState.KEYS_CHANGED, peers().first { it.deviceId == "dev_b" }.state)
        assertEquals(PairingError.KEYS_CHANGED, pairing.startOffer("dev_b").error())
        val offer = Pairing.offer(replaced, "dev_a", myKeys!!, now.epochSecond)
        assertEquals(PairingError.KEYS_CHANGED, pairing.answer(offer.qrText).error())
    }

    @Test
    fun aPinnedPhoneMissingFromTheRosterIsUnavailable() = runTest {
        enrollAndRegister()
        pairing.confirm(pairing.answer(Pairing.offer(peer, "dev_a", myKeys!!, now.epochSecond).qrText).value()).value()
        roster.remove("dev_b")
        assertEquals(EncryptionPeer("dev_b", "Tablet", PeerState.UNAVAILABLE), peers().last())

        pairing.forget("dev_b")
        assertTrue(peers().none { it.deviceId == "dev_b" })
    }

    @Test
    fun pairingNeedsRegisteredKeysThatMatchTheServer() = runTest {
        val base = server.url("/").toString().trimEnd('/')
        sessions.enroll(base, "KEY", "Pixel")
        assertEquals(PairingError.NOT_READY, pairing.startOffer("dev_b").error())

        assertEquals(EncryptionStatus.READY, deviceKeys.ensureRegistered())
        myKeys = me().keys.publicKeys
        assertEquals(PairingError.OWN_KEYS_DIFFER, pairing.startOffer("dev_b").error())
    }

    @Test
    fun serverProblemsAreReported() = runTest {
        enrollAndRegister()
        rosterError = "CRYPTO_SINGLE_ACCOUNT_REQUIRED"
        assertEquals(PairingError.NEEDS_ONE_ACCOUNT, pairing.peers().error())
        rosterError = "SOMETHING_ELSE"
        assertEquals(PairingError.UNAVAILABLE, pairing.startOffer("dev_b").error())
    }

    @Test
    fun scanningTheWrongCodeSaysSo() = runTest {
        enrollAndRegister()
        assertEquals(PairingError.NOT_A_PAIRING_CODE, pairing.answer("https://example.com").error())
        val offer = pairing.startOffer("dev_b").value()
        // This phone's own offer is not for it.
        assertEquals(PairingError.NOT_FOR_THIS_DEVICE, pairing.answer(offer.qrText).error())
        assertEquals(PairingError.WRONG_STEP, pairing.finish(offer, offer.qrText).error())
    }

    @Test
    fun removingTheDeviceForgetsPairedPhones() = runTest {
        enrollAndRegister()
        pairing.confirm(pairing.answer(Pairing.offer(peer, "dev_a", myKeys!!, now.epochSecond).qrText).value()).value()
        assertEquals(RemoveResult.REMOVED, sessions.removeDevice())
        assertFalse(store.raw().contains("pairedDevices"))
    }
}
