package mby.selfpush.core.data

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mby.selfpush.core.crypto.DeviceKeys
import mby.selfpush.core.crypto.PairedPeer
import mby.selfpush.core.crypto.Pairing
import mby.selfpush.core.crypto.PairingIdentity
import mby.selfpush.core.crypto.PairingResult
import mby.selfpush.core.crypto.PublicKeys
import mby.selfpush.core.crypto.Vouching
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    /** The other devices, played by the crypto module directly. */
    private val tablet = PairingIdentity(instance, "mehyar", "dev_b", DeviceKeys.generate())
    private val laptop = PairingIdentity(instance, "mehyar", "dev_c", DeviceKeys.generate())
    private val watch = PairingIdentity(instance, "mehyar", "dev_d", DeviceKeys.generate())

    private var myKeys: PublicKeys? = null
    private var rosterError: String? = null
    private val roster = linkedMapOf<String, Pair<String, PublicKeys?>>(
        "dev_b" to ("Tablet" to tablet.keys.publicKeys),
        "dev_e" to ("Phone" to null),
    )

    /** Vouches the server lists: subject to (voucher, signature). */
    private val vouches = linkedMapOf<String, MutableList<Pair<String, String>>>()

    /** Messages waiting for this device, and messages it sent. */
    private val mailbox = CopyOnWriteArrayList<Pair<String, ByteArray>>()
    private val sent = CopyOnWriteArrayList<Pair<String, ByteArray>>()
    private val joined = CopyOnWriteArrayList<Pair<String, String>>()

    /** Envelope sends this device made, envelopes waiting for it, and the IDs it acknowledged. */
    private val envelopeSends = CopyOnWriteArrayList<kotlinx.serialization.json.JsonObject>()
    private val waiting = CopyOnWriteArrayList<String>()
    private val acked = CopyOnWriteArrayList<Long>()
    private val shown = CopyOnWriteArrayList<Pair<String, String>>()
    private lateinit var messages: EncryptedMessages
    private lateinit var mirror: MirrorRepository
    private var mirrorScheduled = 0
    private val displayed = CopyOnWriteArrayList<String>()
    private val executed = CopyOnWriteArrayList<String>()
    private val smsSent = CopyOnWriteArrayList<String>()
    private lateinit var sms: SmsRepository

    /** The phone's SMS store as the fake [SmsStore] serves it. */
    private var storeConversations: List<SmsConversation>? = emptyList()
    private var storeMessages: List<SmsMessage>? = emptyList()
    private val smsStore = object : SmsStore {
        override fun conversations(limit: Int) = storeConversations?.take(limit)

        override fun messages(thread: Long, before: Long?, limit: Int) =
            storeMessages?.filter { before == null || it.at < before }?.take(limit)

        override fun contacts(search: String, limit: Int) =
            listOf(SmsContact("Anna", "+4915100000000", "Mobile"), SmsContact("Ben", "+447700900000"))
                .filter { it.name.contains(search, ignoreCase = true) || it.number.contains(search) }.take(limit)

        override fun sims() = listOf(SmsSim(1, "Three"), SmsSim(2, "MEDIONmobile"))

        override fun defaultSim() = 1

        override fun threadOf(address: String) = 7L

        override fun nameOf(address: String) = "Anna"
    }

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
        pairing = PairingRepository(store, sessions, api, deviceKeys, clock) { name, by -> joined += name to by }
        val sender = EnvelopeSender(sessions, api, clock)
        val display = object : MirrorDisplay {
            override fun show(sourceId: String, sourceName: String, item: MirrorItem) {
                displayed += "show $sourceName ${item.title}"
            }

            override fun hide(sourceId: String, id: String) {
                displayed += "hide $id"
            }

            override fun hideAll() {
                displayed += "hide all"
            }

            override fun status(sourceId: String, sourceName: String, id: String, outcome: ActionOutcome?) {
                displayed += "status $sourceName $id ${outcome ?: "sending"}"
            }
        }
        val executor = object : ActionExecutor {
            override suspend fun dismiss(itemId: String): ActionOutcome {
                executed += "dismiss $itemId"
                return ActionOutcome.DONE
            }

            override suspend fun invoke(itemId: String, index: Int, title: String, text: String?): ActionOutcome {
                executed += "invoke $itemId $index $title $text"
                return ActionOutcome.DONE
            }
        }
        mirror = MirrorRepository(store, pairing, sender, { mirrorScheduled++ }, display, executor, clock)
        val smsDisplay = object : SmsDisplay {
            override fun show(sourceId: String, sourceName: String, text: SmsText) {
                displayed += "sms $sourceName ${text.name} ${text.text}"
            }

            override fun sending(sourceId: String, sourceName: String, address: String, text: String) {
                displayed += "sms sending $sourceName $address $text"
            }

            override fun status(sourceId: String, sourceName: String, address: String, outcome: SmsOutcome, code: Int?) {
                displayed += "sms status $sourceName $address $outcome $code"
            }
        }
        sms = SmsRepository(store, smsDisplay, { id, to, text, sim -> smsSent += "$id $to $text $sim"; true }, { mirrorScheduled++ }, clock, smsStore, FakeKeyCipher())
        messages = EncryptedMessages(store, sessions, api, pairing, clock, { from, text -> shown += from to text }, sender, mirror, sms)
    }

    @After
    fun tearDown() {
        server.close()
        database.close()
    }

    @Synchronized
    private fun handle(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        val body = request.body?.utf8().orEmpty()
        return when {
            path == "/api/v1/enrollments/exchange" -> reply(
                201,
                """{"device":{"id":"dev_a","name":"Pixel"},"username":"mehyar","token":"ABCDEFGHIJKLMNOPQRSTUVWXYZ","token_type":"Bearer"}""",
            )
            path == "/api/v1/devices/dev_a/crypto-keys" -> {
                val json = Json.parseToJsonElement(body).jsonObject
                myKeys = PublicKeys.decode(
                    json.getValue("encryption_public_key").jsonPrimitive.content,
                    json.getValue("signing_public_key").jsonPrimitive.content,
                )
                reply(204, "")
            }
            path == "/api/v1/crypto/roster" -> rosterError?.let { reply(409, """{"error":{"code":"$it","message":"no"}}""") }
                ?: reply(200, rosterJson())
            path.startsWith("/api/v1/crypto/vouches/") -> {
                val subject = path.substringAfterLast('/')
                val signature = Json.parseToJsonElement(body).jsonObject.getValue("signature").jsonPrimitive.content
                vouches.getOrPut(subject) { mutableListOf() }.apply {
                    removeAll { it.first == "dev_a" }
                    add("dev_a" to signature)
                }
                reply(204, "")
            }
            path == "/api/v1/crypto/pairing-messages" && request.method == "POST" -> {
                val json = Json.parseToJsonElement(body).jsonObject
                sent += json.getValue("to").jsonPrimitive.content to decoder.decode(json.getValue("body").jsonPrimitive.content)
                reply(204, "")
            }
            path == "/api/v1/crypto/pairing-messages" -> {
                val messages = mailbox.toList().also { mailbox.clear() }
                val items = messages.joinToString(",") { (from, b) -> """{"from":"$from","body":"${encoder.encodeToString(b)}"}""" }
                reply(200, """{"messages":[$items]}""")
            }
            path == "/api/v1/crypto/envelopes" && request.method == "POST" -> {
                envelopeSends += Json.parseToJsonElement(body).jsonObject
                reply(204, "")
            }
            path == "/api/v1/crypto/envelopes" -> reply(200, """{"envelopes":[${waiting.joinToString(",")}]}""")
            path.startsWith("/api/v1/crypto/envelopes/") -> {
                acked += path.substringAfterLast('/').toLong()
                reply(204, "")
            }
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
            val vouchJson = vouches[id].orEmpty().joinToString(",") { (by, sig) -> """{"by":"$by","signature":"$sig"}""" }
            """{"id":"$id","name":"$name","created_at":"2026-12-01T00:00:00Z","crypto_ready":${keys != null}$keyFields,"vouches":[$vouchJson]}"""
        }
        return """{"server_instance_id":"$instance","devices":[$devices]}"""
    }

    private fun reply(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    private suspend fun enrollAndRegister() {
        val base = server.url("/").toString().trimEnd('/')
        assertEquals(EnrollResult.Success, sessions.enroll(base, "KEY", "Pixel"))
        assertEquals(EncryptionStatus.READY, deviceKeys.ensureRegistered())
    }

    private fun <T> PairingOutcome<T>.value(): T = when (this) {
        is PairingOutcome.Success -> value
        is PairingOutcome.Failed -> throw AssertionError("failed: $error")
    }

    private fun <T> PairingResult<T>.value(): T = when (this) {
        is PairingResult.Success -> value
        is PairingResult.Failure -> throw AssertionError("failed: $reason")
    }

    private fun PairingOutcome<*>.error() = (this as? PairingOutcome.Failed)?.error

    private fun rosterKeysFor(id: String): PublicKeys? = if (id == "dev_a") myKeys else roster[id]?.second

    private suspend fun peers() = pairing.peers().value()

    private fun me() = PairingIdentity(instance, "mehyar", "dev_a", DeviceKeys.generate())

    /** The tablet scans this device's code; returns the check this device reaches and the tablet's words. */
    private suspend fun pairByShowingCode(peer: PairingIdentity = tablet): Pair<PairingCheck, List<String>> {
        val showing = pairing.showCode().value()
        assertNull(pairing.checkForHello(showing).value())
        val scan = Pairing.scan(peer, showing.qrText, ::rosterKeysFor, now.epochSecond).value()
        mailbox += peer.deviceId to scan.hello
        val check = pairing.checkForHello(showing).value()!!
        val (to, answer) = sent.single()
        assertEquals(peer.deviceId, to)
        val done = Pairing.finish(scan, "dev_a", answer, now.epochSecond).value()
        return check to done.words
    }

    @Test
    fun peersShowWhoCanBePaired() = runTest {
        enrollAndRegister()
        assertEquals(
            listOf(
                EncryptionPeer("dev_b", "Tablet", PeerState.UNPAIRED),
                EncryptionPeer("dev_e", "Phone", PeerState.NOT_READY),
            ),
            peers(),
        )
    }

    @Test
    fun thisDeviceShowsItsCodeAndAcceptsTheScanner() = runTest {
        enrollAndRegister()
        val (check, tabletWords) = pairByShowingCode()
        assertEquals(tabletWords, check.words)
        assertEquals("Tablet", check.peerName)

        pairing.confirm(check).value()
        assertEquals(EncryptionPeer("dev_b", "Tablet", PeerState.PAIRED), peers().first { it.deviceId == "dev_b" })
        // This device vouched for the tablet, with a statement the tablet's other devices can check.
        val signature = decoder.decode(vouches.getValue("dev_b").single { it.first == "dev_a" }.second)
        assertTrue(Vouching.verify(instance, "mehyar", "dev_a", myKeys!!, PairedPeer("dev_b", tablet.keys.publicKeys), signature))
        assertTrue(joined.isEmpty())
    }

    @Test
    fun thisDeviceScansACodeAndAcceptsTheShower() = runTest {
        enrollAndRegister()
        val code = Pairing.showCode(tablet, now.epochSecond)
        val scanning = pairing.scan(code.qrText).value()
        assertEquals("Tablet", scanning.peerName)
        assertNull(pairing.checkForAnswer(scanning).value())

        val (to, hello) = sent.single()
        assertEquals("dev_b", to)
        val answered = Pairing.answer(code, "dev_a", hello, ::rosterKeysFor, now.epochSecond).value()
        mailbox += "dev_b" to answered.answer
        val check = pairing.checkForAnswer(scanning).value()!!
        assertEquals(answered.words, check.words)

        pairing.confirm(check).value()
        assertEquals(PeerState.PAIRED, peers().first { it.deviceId == "dev_b" }.state)
    }

    @Test
    fun leftoverMessagesAreSkipped() = runTest {
        enrollAndRegister()
        val showing = pairing.showCode().value()
        // A hello for an earlier code of this device, and a message of the wrong kind.
        val old = PairingIdentity(instance, "mehyar", "dev_a", DeviceKeys.generate())
        val oldCode = Pairing.showCode(old, now.epochSecond)
        val oldHello = Pairing.scan(tablet, oldCode.qrText, { if (it == "dev_a") old.keys.publicKeys else rosterKeysFor(it) }, now.epochSecond)
            .value().hello
        mailbox += "dev_b" to oldHello
        mailbox += "dev_b" to byteArrayOf(2, 3)
        assertNull(pairing.checkForHello(showing).value())

        val scan = Pairing.scan(tablet, showing.qrText, ::rosterKeysFor, now.epochSecond).value()
        mailbox += "dev_b" to scan.hello
        assertTrue(pairing.checkForHello(showing).value() != null)
    }

    @Test
    fun confirmingChecksTheRosterAgain() = runTest {
        enrollAndRegister()
        val (check, _) = pairByShowingCode()

        roster["dev_b"] = "Tablet" to DeviceKeys.generate().publicKeys
        assertEquals(PairingError.KEYS_DIFFER, pairing.confirm(check).error())
        roster.remove("dev_b")
        assertEquals(PairingError.PEER_UNAVAILABLE, pairing.confirm(check).error())
        assertFalse(store.raw().contains("pairedDevices"))
    }

    @Test
    fun changedKeysAreNeverTrustedAgain() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()

        val replaced = PairingIdentity(instance, "mehyar", "dev_b", DeviceKeys.generate())
        roster["dev_b"] = "Tablet" to replaced.keys.publicKeys
        assertEquals(PeerState.KEYS_CHANGED, peers().first { it.deviceId == "dev_b" }.state)
        val code = Pairing.showCode(replaced, now.epochSecond)
        assertEquals(PairingError.KEYS_CHANGED, pairing.scan(code.qrText).error())
        // A vouch for the new keys doesn't replace them either.
        roster["dev_c"] = "Laptop" to laptop.keys.publicKeys
        vouches["dev_c"] = mutableListOf("dev_b" to encoder.encodeToString(Vouching.vouch(replaced, PairedPeer("dev_c", laptop.keys.publicKeys))))
        pairing.refresh()
        assertEquals(PeerState.UNPAIRED, peers().first { it.deviceId == "dev_c" }.state)
    }

    @Test
    fun aPairedDeviceMissingFromTheRosterIsUnavailable() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        roster.remove("dev_b")
        assertEquals(EncryptionPeer("dev_b", "Tablet", PeerState.UNAVAILABLE), peers().last())

        pairing.forget("dev_b")
        assertTrue(peers().none { it.deviceId == "dev_b" })
    }

    @Test
    fun pairingNeedsRegisteredKeysThatMatchTheServer() = runTest {
        val base = server.url("/").toString().trimEnd('/')
        sessions.enroll(base, "KEY", "Pixel")
        assertEquals(PairingError.NOT_READY, pairing.showCode().error())

        assertEquals(EncryptionStatus.READY, deviceKeys.ensureRegistered())
        myKeys = me().keys.publicKeys
        assertEquals(PairingError.OWN_KEYS_DIFFER, pairing.showCode().error())
    }

    @Test
    fun serverProblemsAreReported() = runTest {
        enrollAndRegister()
        rosterError = "CRYPTO_SINGLE_ACCOUNT_REQUIRED"
        assertEquals(PairingError.NEEDS_ONE_ACCOUNT, pairing.peers().error())
        rosterError = "SOMETHING_ELSE"
        assertEquals(PairingError.UNAVAILABLE, pairing.showCode().error())
    }

    @Test
    fun scanningTheWrongCodeSaysSo() = runTest {
        enrollAndRegister()
        assertEquals(PairingError.NOT_A_PAIRING_CODE, pairing.scan("https://example.com").error())
        val own = pairing.showCode().value()
        assertEquals(PairingError.NOT_FOR_THIS_DEVICE, pairing.scan(own.qrText).error())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun vouchedDevicesAreAcceptedAndAnnounced() = runTest {
        enrollAndRegister()
        // The tablet paired the laptop, and the laptop paired the watch.
        roster["dev_c"] = "Laptop" to laptop.keys.publicKeys
        roster["dev_d"] = "Watch" to watch.keys.publicKeys
        vouches["dev_c"] = mutableListOf("dev_b" to encoder.encodeToString(Vouching.vouch(tablet, PairedPeer("dev_c", laptop.keys.publicKeys))))
        vouches["dev_d"] = mutableListOf("dev_c" to encoder.encodeToString(Vouching.vouch(laptop, PairedPeer("dev_d", watch.keys.publicKeys))))
        // Nothing is accepted before this device trusts any voucher.
        pairing.refresh()
        assertTrue(peers().none { it.state == PeerState.PAIRED })

        pairing.confirm(pairByShowingCode().first).value()
        assertEquals(
            listOf(
                EncryptionPeer("dev_b", "Tablet", PeerState.PAIRED),
                EncryptionPeer("dev_e", "Phone", PeerState.NOT_READY),
                EncryptionPeer("dev_c", "Laptop", PeerState.PAIRED, pairedBy = "Tablet"),
                EncryptionPeer("dev_d", "Watch", PeerState.PAIRED, pairedBy = "Laptop"),
            ),
            peers(),
        )
        assertEquals(listOf("Laptop" to "Tablet", "Watch" to "Laptop"), joined.toList())
        // This device vouches for everything it accepted, once.
        for (id in listOf("dev_b", "dev_c", "dev_d")) {
            assertEquals(1, vouches.getValue(id).count { it.first == "dev_a" })
        }
        pairing.refresh()
        assertEquals(2, joined.size)
        assertEquals(1, vouches.getValue("dev_c").count { it.first == "dev_a" })
    }

    @Test
    fun forgedOrUnacceptedVouchesAreIgnored() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        roster["dev_c"] = "Laptop" to laptop.keys.publicKeys
        roster["dev_d"] = "Watch" to watch.keys.publicKeys
        val stranger = PairingIdentity(instance, "mehyar", "dev_e", DeviceKeys.generate())
        // Signed by the tablet's ID but another key, or by a device this one never accepted.
        vouches["dev_c"] = mutableListOf("dev_b" to encoder.encodeToString(Vouching.vouch(stranger, PairedPeer("dev_c", laptop.keys.publicKeys))))
        vouches["dev_d"] = mutableListOf("dev_e" to encoder.encodeToString(Vouching.vouch(stranger, PairedPeer("dev_d", watch.keys.publicKeys))))
        pairing.refresh()
        assertEquals(PeerState.UNPAIRED, peers().first { it.deviceId == "dev_c" }.state)
        assertEquals(PeerState.UNPAIRED, peers().first { it.deviceId == "dev_d" }.state)
        assertTrue(joined.isEmpty())
    }

    @Test
    fun removingTheDeviceForgetsPairedDevices() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        assertEquals(RemoveResult.REMOVED, sessions.removeDevice())
        assertFalse(store.raw().contains("pairedDevices"))
    }

    private fun waitingEnvelope(id: Long, from: String, messageId: ByteArray, body: ByteArray) =
        """{"id":$id,"from":"$from","message_id":"${encoder.encodeToString(messageId)}","expires_at":${now.epochSecond + 3600},"body":"${encoder.encodeToString(body)}"}"""

    @Test
    fun aTestMessageIsEncryptedToEveryPairedDevice() = runTest {
        enrollAndRegister()
        assertEquals(PairingError.NO_RECIPIENTS, messages.sendTest("hi").error())
        pairing.confirm(pairByShowingCode().first).value()

        assertEquals(listOf("Tablet"), messages.sendTest("hi").value())
        val send = envelopeSends.single()
        val messageId = decoder.decode(send.getValue("message_id").jsonPrimitive.content)
        val item = send.getValue("envelopes").let { it as kotlinx.serialization.json.JsonArray }.single().jsonObject
        assertEquals("dev_b", item.getValue("to").jsonPrimitive.content)
        val opened = mby.selfpush.core.crypto.Envelopes.open(
            tablet, "dev_a", messageId, decoder.decode(item.getValue("body").jsonPrimitive.content),
            { if (it == "dev_a") myKeys else null }, now.epochSecond,
        )
        val envelope = (opened as mby.selfpush.core.crypto.EnvelopeResult.Opened).envelope
        assertEquals("hi", envelope.payload.body.decodeToString())
        assertEquals("test", envelope.payload.type)
    }

    @Test
    fun receivedEnvelopesAreCheckedStoredOnceAndAcknowledged() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        roster["dev_c"] = "Laptop" to laptop.keys.publicKeys
        val me = mby.selfpush.core.crypto.PairedPeer("dev_a", myKeys!!)
        val id = mby.selfpush.core.crypto.Envelopes.newMessageId()
        val payload = mby.selfpush.core.crypto.Payload("test", "hello".encodeToByteArray())
        val good = mby.selfpush.core.crypto.Envelopes.seal(tablet, me, id, now.epochSecond, now.epochSecond + 3600, payload)
        val tampered = good.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        val otherId = mby.selfpush.core.crypto.Envelopes.newMessageId()
        val fromLaptop = mby.selfpush.core.crypto.Envelopes.seal(laptop, me, otherId, now.epochSecond, now.epochSecond + 3600, payload)
        waiting += waitingEnvelope(1, "dev_b", id, good)
        // The same message again, as a retried send would deliver it.
        waiting += waitingEnvelope(2, "dev_b", id, good)
        waiting += waitingEnvelope(3, "dev_b", mby.selfpush.core.crypto.Envelopes.newMessageId(), tampered)
        // From a device this one hasn't accepted yet: left on the server.
        waiting += waitingEnvelope(4, "dev_c", otherId, fromLaptop)

        messages.receive()
        val inbox = messages.inbox.first()
        assertEquals(listOf("Tablet" to "hello"), inbox.messages.map { it.senderName to it.text })
        assertEquals(1, inbox.rejected)
        assertEquals(listOf("Tablet" to "hello"), shown.toList())
        assertEquals(listOf(1L, 2L, 3L), acked.toList())

        // Once vouching accepts the laptop, its envelope opens on the next sync.
        vouches["dev_c"] = mutableListOf("dev_b" to encoder.encodeToString(Vouching.vouch(tablet, PairedPeer("dev_c", laptop.keys.publicKeys))))
        waiting.removeAll { !it.contains("\"id\":4") }
        pairing.refresh()
        messages.receive()
        assertEquals(listOf("Laptop", "Tablet"), messages.inbox.first().messages.map { it.senderName })

        messages.clear()
        assertTrue(messages.inbox.first().messages.isEmpty())
        // Signing out removes received messages too.
        messages.receive()
        assertEquals(RemoveResult.REMOVED, sessions.removeDevice())
        assertFalse(store.raw().contains("hello"))
    }

    private fun mirrorItem(key: String, title: String) = MirrorItem(Mirror.id(key), "com.example.chat", "Chat", title, "text", 1L)

    private fun openSent(send: kotlinx.serialization.json.JsonObject): MirrorBatch {
        val payload = openPayload(send)
        assertEquals(MIRROR_TYPE, payload.type)
        return Mirror.decode(payload.body)!!
    }

    /** Opens a send to the tablet, the only recipient in these tests. */
    private fun openPayload(send: kotlinx.serialization.json.JsonObject): mby.selfpush.core.crypto.Payload {
        val messageId = decoder.decode(send.getValue("message_id").jsonPrimitive.content)
        val item = send.getValue("envelopes").let { it as kotlinx.serialization.json.JsonArray }.single().jsonObject
        val opened = mby.selfpush.core.crypto.Envelopes.open(
            tablet, "dev_a", messageId, decoder.decode(item.getValue("body").jsonPrimitive.content),
            { if (it == "dev_a") myKeys else null }, now.epochSecond,
        ) as mby.selfpush.core.crypto.EnvelopeResult.Opened
        return opened.envelope.payload
    }

    private var nextEnvelope = 100L

    /** Puts a payload from the tablet in this device's mailbox. */
    private fun deliverFromTablet(type: String, body: ByteArray) {
        val me = mby.selfpush.core.crypto.PairedPeer("dev_a", myKeys!!)
        val id = mby.selfpush.core.crypto.Envelopes.newMessageId()
        val payload = mby.selfpush.core.crypto.Payload(type, body)
        val sealed = mby.selfpush.core.crypto.Envelopes.seal(tablet, me, id, now.epochSecond, now.epochSecond + 3600, payload)
        waiting.clear()
        waiting += waitingEnvelope(nextEnvelope++, "dev_b", id, sealed)
    }

    private fun command(id: String, action: Int? = null, sentAt: Long = now.toEpochMilli(), text: String? = null) =
        MirrorActions.encode(ActionCommand(id = id, item = Mirror.id("k1"), action = action, title = "Reply", text = text, sentAt = sentAt))
            .encodeToByteArray()

    private fun sentResult(): ActionResult {
        val payload = openPayload(envelopeSends.last())
        assertEquals(RESULT_TYPE, payload.type)
        return MirrorActions.decodeResult(payload.body)!!
    }

    @Test
    fun aCommandRunsOnceAndItsResultGoesBack() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        mirror.setSendEnabled(true)

        deliverFromTablet(ACTION_TYPE, command("c1", action = 0, text = "on my way"))
        messages.receive()
        assertEquals(listOf("invoke ${Mirror.id("k1")} 0 Reply on my way"), executed.toList())
        assertEquals(SyncOutcome.DONE, mirror.sendPending())
        assertEquals(ActionResult(command = "c1", item = Mirror.id("k1"), outcome = ActionOutcome.DONE), sentResult())
        assertTrue(store.data.first().mirror.outgoing.isEmpty())

        // The same command again, in a new envelope: it doesn't run twice.
        deliverFromTablet(ACTION_TYPE, command("c1", action = 0, text = "on my way"))
        messages.receive()
        assertEquals(1, executed.size)
        // The reply text isn't kept.
        assertFalse(store.raw().contains("on my way"))
    }

    @Test
    fun lateOrUnpermittedCommandsAreRefusedWithoutRunning() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        mirror.setSendEnabled(true)

        deliverFromTablet(ACTION_TYPE, command("late", sentAt = now.toEpochMilli() - 16 * 60 * 1000))
        messages.receive()
        mirror.sendPending()
        assertEquals(ActionOutcome.EXPIRED, sentResult().outcome)

        mirror.setAllowActions(false)
        deliverFromTablet(ACTION_TYPE, command("off"))
        messages.receive()
        mirror.sendPending()
        assertEquals(ActionOutcome.NOT_ALLOWED, sentResult().outcome)
        assertTrue(executed.isEmpty())
    }

    @Test
    fun aCommandInterruptedWhileRunningIsReportedUnknownAndNotRerun() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        mirror.setSendEnabled(true)
        // As if the app stopped after recording the command and before finishing it.
        store.updateData {
            it.copy(mirror = it.mirror.copy(handled = mapOf("c1" to HandledCommand("dev_b", Mirror.id("k1"), null, now.epochSecond - 120))))
        }
        mirror.sendPending()
        assertEquals(ActionOutcome.UNKNOWN, sentResult().outcome)

        deliverFromTablet(ACTION_TYPE, command("c1"))
        messages.receive()
        assertTrue(executed.isEmpty())
    }

    @Test
    fun aTapOnACopyGoesToItsPhoneAndTheResultShowsOnTheCopy() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        mirror.setShowFromOthers(true)
        deliverFromTablet(MIRROR_TYPE, Mirror.encode(MirrorBatch(seq = 1, upserts = listOf(mirrorItem("k1", "chat")))))
        messages.receive()

        mirror.act("dev_b", "Tablet", Mirror.id("k1"), action = 0, title = "Reply", text = "hi")
        assertEquals("status Tablet ${Mirror.id("k1")} sending", displayed.last())
        assertEquals(SyncOutcome.DONE, mirror.sendPending())
        val payload = openPayload(envelopeSends.last())
        assertEquals(ACTION_TYPE, payload.type)
        val sentCommand = MirrorActions.decodeCommand(payload.body)!!
        assertEquals("hi", sentCommand.text)
        assertEquals(0, sentCommand.action)

        val answer = ActionResult(command = sentCommand.id, item = Mirror.id("k1"), outcome = ActionOutcome.GONE)
        deliverFromTablet(RESULT_TYPE, MirrorActions.encode(answer).encodeToByteArray())
        messages.receive()
        assertEquals("status Tablet ${Mirror.id("k1")} GONE", displayed.last())
    }

    @Test
    fun queuedNotificationsAreSentEncryptedInOrder() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        mirror.posted(mirrorItem("k1", "one"))
        mirror.posted(mirrorItem("k1", "one, edited"))
        mirror.posted(mirrorItem("k2", "two"))
        assertEquals(3, mirrorScheduled)
        assertEquals(SyncOutcome.DONE, mirror.sendPending())
        val first = openSent(envelopeSends.single())
        assertEquals(listOf("one, edited", "two"), first.upserts.map { it.title })
        // Nothing queued: nothing sent.
        assertEquals(SyncOutcome.DONE, mirror.sendPending())
        assertEquals(1, envelopeSends.size)

        // A removal is sent only for an item the receivers were told about.
        mirror.removed(Mirror.id("never-sent"))
        assertEquals(SyncOutcome.DONE, mirror.sendPending())
        assertEquals(1, envelopeSends.size)
        mirror.removed(Mirror.id("k1"))
        mirror.sendPending()
        val second = openSent(envelopeSends.last())
        assertEquals(listOf(Mirror.id("k1")), second.removes)
        assertTrue(second.seq > first.seq)

        // Pausing sends an empty snapshot, which removes the rest on the receivers.
        mirror.snapshot(emptyList())
        mirror.sendPending()
        val third = openSent(envelopeSends.last())
        assertTrue(third.snapshot)
        assertTrue(third.upserts.isEmpty())
        mirror.snapshot(emptyList())
        mirror.sendPending()
        assertEquals(3, envelopeSends.size)
    }

    @Test
    fun withNoPairedDeviceTheQueueIsDropped() = runTest {
        enrollAndRegister()
        mirror.posted(mirrorItem("k1", "one"))
        assertEquals(SyncOutcome.DONE, mirror.sendPending())
        assertTrue(envelopeSends.isEmpty())
        assertTrue(store.data.first().mirror.pending.isEmpty)
    }

    @Test
    fun mirroredNotificationsShowOnlyWhenSwitchedOnAndAreForgottenOnSignOut() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        val me = mby.selfpush.core.crypto.PairedPeer("dev_a", myKeys!!)
        var nextId = 10L
        fun deliver(batch: MirrorBatch) {
            val id = mby.selfpush.core.crypto.Envelopes.newMessageId()
            val payload = mby.selfpush.core.crypto.Payload(MIRROR_TYPE, Mirror.encode(batch))
            val sealed = mby.selfpush.core.crypto.Envelopes.seal(tablet, me, id, now.epochSecond, now.epochSecond + 3600, payload)
            waiting.clear()
            waiting += waitingEnvelope(nextId++, "dev_b", id, sealed)
        }

        deliver(MirrorBatch(seq = 1, upserts = listOf(mirrorItem("k1", "hidden"))))
        messages.receive()
        assertTrue(displayed.isEmpty())

        mirror.setShowFromOthers(true)
        deliver(MirrorBatch(seq = 3, upserts = listOf(mirrorItem("k2", "shown"))))
        messages.receive()
        // A late batch about k2 changes nothing.
        deliver(MirrorBatch(seq = 2, removes = listOf(Mirror.id("k2"))))
        messages.receive()
        assertEquals(listOf("show Tablet shown"), displayed.toList())
        // Mirrored content is never kept as history.
        assertFalse(store.raw().contains("shown"))

        mirror.setShowFromOthers(false)
        assertEquals("hide all", displayed.last())
        assertEquals(RemoveResult.REMOVED, sessions.removeDevice())
        assertEquals(StoredMirror(), store.data.first().mirror)
    }

    private fun smsCommand(id: String, sentAt: Long = now.toEpochMilli()) =
        SmsWire.encode(SmsSendCommand(id = id, to = "+4915100000000", text = "on my way", sim = 2, sentAt = sentAt)).encodeToByteArray()

    private fun sentSmsStatus(): SmsStatus {
        val payload = openPayload(envelopeSends.last())
        assertEquals(SMS_STATUS_TYPE, payload.type)
        return SmsWire.decodeStatus(payload.body)!!
    }

    @Test
    fun aNewTextGoesToPairedDevicesOnlyWhileSharing() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        sms.incoming("+4915100000000", "Anna", "not shared", 1L, 2, "MEDIONmobile")
        assertTrue(store.data.first().mirror.outgoing.isEmpty())

        sms.setShareEnabled(true, newestStoreId = 40)
        assertEquals(40L, sms.storePosition())
        sms.incoming("+4915100000000", "Anna", "Your code is 482913", 1L, 2, "MEDIONmobile")
        // The same text found again in the SMS store isn't sent twice, but moves the position on.
        sms.incoming("+4915100000000", "Anna", "Your code is 482913", 1L, 2, "MEDIONmobile", storeId = 41)
        assertEquals(1, store.data.first().mirror.outgoing.count { it.type == SMS_TYPE })
        assertEquals(41L, sms.storePosition())
        assertEquals(SyncOutcome.DONE, mirror.sendPending())
        val payload = openPayload(envelopeSends.last())
        assertEquals(SMS_TYPE, payload.type)
        val text = SmsWire.decodeText(payload.body)!!
        assertEquals("Your code is 482913", text.text)
        assertEquals(2, text.sim)
        // Once sent, nothing of it is kept.
        assertFalse(store.raw().contains("482913"))
    }

    @Test
    fun aReplyIsSentOnceAndItsStatusGoesBack() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        sms.setShareEnabled(true)

        deliverFromTablet(SMS_SEND_TYPE, smsCommand("s1"))
        messages.receive()
        assertEquals(listOf("s1 +4915100000000 on my way 2"), smsSent.toList())
        // A repeat is not sent again.
        deliverFromTablet(SMS_SEND_TYPE, smsCommand("s1"))
        messages.receive()
        assertEquals(1, smsSent.size)

        sms.sent("s1", null)
        mirror.sendPending()
        assertEquals(SmsStatus(command = "s1", to = "+4915100000000", outcome = SmsOutcome.SENT), sentSmsStatus())
        assertFalse(store.raw().contains("on my way"))
    }

    @Test
    fun repliesAreRefusedWhenLateOrNotSharingAndUnknownWhenInterrupted() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()

        deliverFromTablet(SMS_SEND_TYPE, smsCommand("off"))
        messages.receive()
        mirror.sendPending()
        assertEquals(SmsOutcome.NOT_ALLOWED, sentSmsStatus().outcome)

        sms.setShareEnabled(true)
        deliverFromTablet(SMS_SEND_TYPE, smsCommand("late", sentAt = now.toEpochMilli() - 16 * 60 * 1000))
        messages.receive()
        mirror.sendPending()
        assertEquals(SmsOutcome.EXPIRED, sentSmsStatus().outcome)
        assertTrue(smsSent.isEmpty())

        // Handed to Android, but the app stopped before Android reported.
        store.updateData {
            it.copy(sms = it.sms.copy(handled = it.sms.handled + ("lost" to HandledSend("dev_b", "+4915100000000", null, now.epochSecond - 600))))
        }
        sms.recover()
        mirror.sendPending()
        assertEquals(SmsOutcome.UNKNOWN, sentSmsStatus().outcome)
    }

    @Test
    fun sharedTextsAndReplyStatusShowOnTheOtherDevice() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        val text = SmsText(id = "t1", address = "+4915100000000", name = "Anna", text = "hello", at = 1L)
        deliverFromTablet(SMS_TYPE, SmsWire.encode(text).encodeToByteArray())
        messages.receive()
        assertEquals("sms Tablet Anna hello", displayed.last())

        sms.reply("dev_b", "Tablet", "+4915100000000", "hi back", 2)
        assertEquals("sms sending Tablet +4915100000000 hi back", displayed.last())
        mirror.sendPending()
        val payload = openPayload(envelopeSends.last())
        assertEquals(SMS_SEND_TYPE, payload.type)
        val command = SmsWire.decodeCommand(payload.body)!!
        assertEquals(2, command.sim)

        val status = SmsStatus(command = command.id, to = "+4915100000000", outcome = SmsOutcome.FAILED, code = 4)
        deliverFromTablet(SMS_STATUS_TYPE, SmsWire.encode(status).encodeToByteArray())
        messages.receive()
        assertEquals("sms status Tablet +4915100000000 FAILED 4", displayed.last())
        assertFalse(store.raw().contains("hello"))
    }

    @Test
    fun sharingIsAnnouncedOnceToEachPairedDevice() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        sms.setShareEnabled(true)
        sms.announce()
        assertEquals(1, store.data.first().mirror.outgoing.size)
        mirror.sendPending()
        val payload = openPayload(envelopeSends.last())
        assertEquals(SMS_SHARE_TYPE, payload.type)
        assertEquals(SmsShareNotice(on = true, sims = smsStore.sims(), defaultSim = 1), SmsBrowse.decodeNotice(payload.body))

        sms.setShareEnabled(false)
        mirror.sendPending()
        assertEquals(SmsShareNotice(on = false), SmsBrowse.decodeNotice(openPayload(envelopeSends.last()).body))
    }

    @Test
    fun aSharingPhoneShowsUntilItStops() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        assertTrue(sms.sharingPhones.first().isEmpty())

        deliverFromTablet(SMS_SHARE_TYPE, SmsBrowse.encode(SmsShareNotice(on = true, sims = listOf(SmsSim(1, "Three")), defaultSim = 1)).encodeToByteArray())
        messages.receive()
        assertEquals(listOf(SharingPhone("dev_b", "Tablet", listOf(SmsSim(1, "Three")), 1)), sms.sharingPhones.first())

        deliverFromTablet(SMS_SHARE_TYPE, SmsBrowse.encode(SmsShareNotice(on = false)).encodeToByteArray())
        messages.receive()
        assertTrue(sms.sharingPhones.first().isEmpty())

        // A shared text also says the phone shares, even if its notice was lost.
        deliverFromTablet(SMS_TYPE, SmsWire.encode(SmsText(id = "t1", address = "+4915100000000", text = "hi", at = 1L)).encodeToByteArray())
        messages.receive()
        assertEquals(listOf("dev_b"), sms.sharingPhones.first().map { it.id })
    }

    @Test
    fun aSharingPhoneRemovedFromTheAccountLeavesTheSmsTab() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        deliverFromTablet(SMS_SHARE_TYPE, SmsBrowse.encode(SmsShareNotice(on = true, sims = listOf(SmsSim(1, "Three")), defaultSim = 1)).encodeToByteArray())
        messages.receive()
        assertEquals(listOf("dev_b"), sms.sharingPhones.first().map { it.id })

        roster.remove("dev_b")
        pairing.refresh()
        assertTrue(sms.sharingPhones.first().isEmpty())
        assertEquals(PeerState.UNAVAILABLE, peers().first { it.deviceId == "dev_b" }.state)
    }

    @Test
    fun sharedTextsStayForADayAndGoWhenThePhoneStopsSharing() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        val first = SmsText(id = "t1", address = "+4915100000000", text = "kept-one", at = 10L)
        val second = SmsText(id = "t2", address = "+4915100000001", text = "two", at = 20L)
        for (text in listOf(first, second, first)) {
            deliverFromTablet(SMS_TYPE, SmsWire.encode(text).encodeToByteArray())
            messages.receive()
        }
        // Newest first, each once, and sealed on disk.
        assertEquals(listOf(second, first), sms.recentTexts("dev_b").first())
        assertTrue(sms.recentTexts("dev_other").first().isEmpty())
        assertFalse(store.raw().contains("kept-one"))

        deliverFromTablet(SMS_SHARE_TYPE, SmsBrowse.encode(SmsShareNotice(on = false)).encodeToByteArray())
        messages.receive()
        assertTrue(sms.recentTexts("dev_b").first().isEmpty())
        assertEquals(null, store.data.first().sms.recent)
    }

    @Test
    fun questionsAreAnsweredFromTheStoreInOneEnvelope() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        storeConversations = listOf(SmsConversation(7, "+4915100000000", "Anna", "x".repeat(500), 5L, unread = true, sim = 2))
        storeMessages = (1..150).map { SmsMessage(it.toLong(), "m$it " + "y".repeat(400), at = 1000L - it) }

        suspend fun ask(query: SmsQuery): SmsAnswer {
            deliverFromTablet(SMS_QUERY_TYPE, SmsBrowse.encode(query).encodeToByteArray())
            messages.receive()
            mirror.sendPending()
            val payload = openPayload(envelopeSends.last())
            assertEquals(SMS_ANSWER_TYPE, payload.type)
            assertTrue(payload.body.size <= SmsBrowse.MAX_ANSWER_BYTES)
            return SmsBrowse.decodeAnswer(payload.body)!!
        }

        // Not sharing: nothing is read.
        assertEquals(SmsAnswerOutcome.NOT_ALLOWED, ask(SmsQuery(id = "q0", sentAt = now.toEpochMilli())).outcome)

        sms.setShareEnabled(true)
        mirror.sendPending()
        val list = ask(SmsQuery(id = "q1", sentAt = now.toEpochMilli()))
        assertEquals(SmsAnswerOutcome.OK, list.outcome)
        assertEquals(SmsBrowse.SNIPPET, list.conversations!!.single().snippet.length)
        assertEquals(smsStore.sims(), list.sims)

        // 100 messages don't fit in one envelope: the newest that fit come, and more says there are older ones.
        val page = ask(SmsQuery(id = "q2", thread = 7, sentAt = now.toEpochMilli()))
        val got = page.messages!!
        assertTrue(got.size in 10 until 100)
        assertEquals("m1", got.first().text.substringBefore(' '))
        assertTrue(page.more)
        val older = ask(SmsQuery(id = "q3", thread = 7, before = got.last().at, sentAt = now.toEpochMilli()))
        assertEquals(got.last().id + 1, older.messages!!.first().id)

        assertEquals(SmsAnswerOutcome.EXPIRED, ask(SmsQuery(id = "q4", sentAt = now.toEpochMilli() - 3 * 60 * 1000)).outcome)

        // A search answers with matching contacts only.
        val found = ask(SmsQuery(id = "q5", search = "ann", sentAt = now.toEpochMilli()))
        assertEquals(listOf(SmsContact("Anna", "+4915100000000", "Mobile")), found.contacts)
        assertNull(found.conversations)
        assertFalse(store.raw().contains("Anna"))
        assertFalse(store.raw().contains("yyyy"))
    }

    @Test
    fun answersAndSendResultsReachTheScreenWithoutBeingKept() = runTest {
        enrollAndRegister()
        pairing.confirm(pairByShowingCode().first).value()
        val queryId = sms.ask("dev_b", thread = 7)!!
        mirror.sendPending()
        val query = SmsBrowse.decodeQuery(openPayload(envelopeSends.last()).body)!!
        assertEquals(queryId, query.id)
        assertEquals(7L, query.thread)

        val reply = async(start = CoroutineStart.UNDISPATCHED) { sms.replies.first() }
        val answer = SmsAnswer(
            query = queryId, outcome = SmsAnswerOutcome.OK,
            messages = listOf(SmsMessage(3, "secret words", 9L, SmsMessageState.SENT, sim = 2)), more = true,
        )
        deliverFromTablet(SMS_ANSWER_TYPE, SmsBrowse.encode(answer).encodeToByteArray())
        messages.receive()
        val got = reply.await()
        assertEquals(queryId, got.queryId)
        assertEquals("secret words", got.messages.single().text)
        assertTrue(got.more)
        assertFalse(store.raw().contains("secret words"))

        val commandId = sms.reply("dev_b", "Tablet", "+4915100000000", "typed here", 2)!!
        val result = async(start = CoroutineStart.UNDISPATCHED) { sms.sendResults.first() }
        val status = SmsStatus(command = commandId, to = "+4915100000000", outcome = SmsOutcome.SENT)
        deliverFromTablet(SMS_STATUS_TYPE, SmsWire.encode(status).encodeToByteArray())
        messages.receive()
        assertEquals(SmsSendResult("dev_b", commandId, SmsOutcome.SENT, null), result.await())
    }
}
