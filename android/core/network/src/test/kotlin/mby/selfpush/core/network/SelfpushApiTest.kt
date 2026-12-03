package mby.selfpush.core.network

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SelfpushApiTest {
    private val server = MockWebServer()
    private val api = SelfpushApi(selfpushHttpClient())
    private lateinit var base: String
    private val token = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"

    @Before
    fun start() {
        server.start()
        base = server.url("/").toString().trimEnd('/')
    }

    @After
    fun stop() = server.close()

    private fun respond(code: Int, body: String = "") =
        server.enqueue(MockResponse.Builder().code(code).body(body).build())

    private fun credential() = DeviceCredential(base, "dev_1", token)

    @Test
    fun exchangeReturnsTheCredential() = runTest {
        respond(
            201,
            """{"device":{"id":"dev_1","name":"Pixel","created_at":"2026-01-01T00:00:00Z","push_registered":false,"current":true},
               "username":"mehyar","token":"$token","token_type":"Bearer","extra":1}""",
        )

        val result = api.exchange(base, "KEY", "Pixel")

        assertEquals(ApiResult.Success(Enrolled(credential(), "Pixel", "mehyar")), result)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/enrollments/exchange", request.url.encodedPath)
        assertEquals("""{"key":"KEY","name":"Pixel"}""", request.body?.utf8())
    }

    @Test
    fun exchangeRejectsUnusableCredentials() = runTest {
        for (body in listOf(
            """{"device":{"id":"../x","name":"P"},"username":"u","token":"$token","token_type":"Bearer"}""",
            """{"device":{"id":"dev_1","name":"P"},"username":"u","token":"has space in it ok","token_type":"Bearer"}""",
            """{"device":{"id":"dev_1","name":"P"},"username":"u","token":"$token","token_type":"Basic"}""",
            """<html>ok</html>""",
        )) {
            respond(201, body)
            assertTrue(body, api.exchange(base, "KEY", "P") is ApiResult.InvalidResponse)
        }
    }

    @Test
    fun mapsSelfpushErrors() = runTest {
        respond(410, """{"error":{"code":"ENROLLMENT_EXPIRED","message":"The enrollment key expired"}}""")

        val result = api.exchange(base, "KEY", "P") as ApiResult.HttpError

        assertEquals(ApiResult.HttpError(410, "ENROLLMENT_EXPIRED", "The enrollment key expired"), result)
        assertFalse(result.credentialRejected)
    }

    @Test
    fun recognizesARevokedCredential() = runTest {
        respond(401, """{"error":{"code":"DEVICE_REVOKED","message":"This device was revoked"}}""")

        val result = api.me(credential()) as ApiResult.HttpError

        assertTrue(result.credentialRejected)
        assertEquals("Bearer $token", server.takeRequest().headers["Authorization"])
    }

    @Test
    fun aForeign401IsNotARejection() = runTest {
        respond(401, "<html>Proxy login</html>")

        val result = api.me(credential()) as ApiResult.HttpError

        assertEquals(401, result.status)
        assertFalse(result.credentialRejected)
    }

    @Test
    fun recognizesADisabledAccount() = runTest {
        respond(403, """{"error":{"code":"ACCOUNT_DISABLED","message":"Account disabled"}}""")

        val result = api.putPushEndpoint(credential(), "https://push.example/up/1") as ApiResult.HttpError

        assertTrue(result.accountDisabled)
        assertFalse(result.credentialRejected)
    }

    @Test
    fun sendsPushEndpointCalls() = runTest {
        respond(204)
        respond(204)
        respond(204)

        assertEquals(ApiResult.Success(Unit), api.putPushEndpoint(credential(), "https://push.example/up/1"))
        assertEquals(ApiResult.Success(Unit), api.deletePushEndpoint(credential()))
        assertEquals(ApiResult.Success(Unit), api.revokeSelf(credential()))

        server.takeRequest().let {
            assertEquals("PUT /api/v1/devices/dev_1/push-endpoint", "${it.method} ${it.url.encodedPath}")
            assertEquals("""{"endpoint":"https://push.example/up/1"}""", it.body?.utf8())
        }
        server.takeRequest().let {
            assertEquals("DELETE /api/v1/devices/dev_1/push-endpoint", "${it.method} ${it.url.encodedPath}")
        }
        server.takeRequest().let {
            assertEquals("DELETE /api/v1/devices/dev_1", "${it.method} ${it.url.encodedPath}")
        }
    }

    @Test
    fun meChecksTheDeviceIsThisOne() = runTest {
        respond(200, """{"username":"mehyar","is_admin":true,"device":{"id":"dev_1","name":"Pixel","push_registered":true}}""")
        respond(200, """{"username":"mehyar","is_admin":true,"device":{"id":"other","name":"Pixel"}}""")

        assertEquals(ApiResult.Success(Me("mehyar", true, "Pixel", true)), api.me(credential()))
        assertTrue(api.me(credential()) is ApiResult.InvalidResponse)
    }

    @Test
    fun doesNotFollowRedirects() = runTest {
        server.enqueue(MockResponse.Builder().code(302).setHeader("Location", "https://elsewhere.example/").build())

        val result = api.me(credential()) as ApiResult.HttpError

        assertEquals(302, result.status)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun reportsNetworkFailures() = runTest {
        server.close()

        assertTrue(api.me(credential()) is ApiResult.NetworkError)
    }

    @Test
    fun putCryptoKeysSendsBothKeys() = runTest {
        respond(204)
        assertEquals(ApiResult.Success(Unit), api.putCryptoKeys(credential(), "enc", "sig"))
        val request = server.takeRequest()
        assertEquals("PUT /api/v1/devices/dev_1/crypto-keys", "${request.method} ${request.url.encodedPath}")
        assertEquals("""{"encryption_public_key":"enc","signing_public_key":"sig"}""", request.body?.utf8())
        assertEquals("Bearer $token", request.headers["Authorization"])
    }

    @Test
    fun cryptoRosterListsDevicesAndKeys() = runTest {
        respond(
            200,
            """{"server_instance_id":"inst","devices":[
                {"id":"dev_1","name":"Pixel","created_at":"2026-01-01T00:00:00Z","crypto_ready":true,
                 "encryption_public_key":"e1","encryption_key_id":"x","signing_public_key":"s1","signing_key_id":"y",
                 "vouches":[{"by":"dev_2","signature":"sig"},{"by":"bad id","signature":"x"}]},
                {"id":"dev_2","name":"Tablet","created_at":"2026-01-01T00:00:00Z","crypto_ready":false},
                {"id":"dev_3","name":"Odd","crypto_ready":false,"encryption_public_key":"e3","signing_public_key":"s3"}
            ]}""",
        )
        val roster = (api.cryptoRoster(credential()) as ApiResult.Success).value
        assertEquals("/api/v1/crypto/roster", server.takeRequest().url.encodedPath)
        assertEquals("inst", roster.serverInstanceId)
        assertEquals(
            listOf(
                RosterDevice("dev_1", "Pixel", "e1", "s1", listOf(RosterVouch("dev_2", "sig"))),
                RosterDevice("dev_2", "Tablet", null, null),
                // Keys without crypto_ready are not used.
                RosterDevice("dev_3", "Odd", null, null),
            ),
            roster.devices,
        )
    }

    @Test
    fun cryptoRosterMustListThisDevice() = runTest {
        respond(200, """{"server_instance_id":"inst","devices":[{"id":"dev_2","name":"Tablet"}]}""")
        assertTrue(api.cryptoRoster(credential()) is ApiResult.InvalidResponse)
        respond(200, """{"server_instance_id":" ","devices":[{"id":"dev_1","name":"Pixel"}]}""")
        assertTrue(api.cryptoRoster(credential()) is ApiResult.InvalidResponse)
    }

    @Test
    fun putVouchSendsTheSignature() = runTest {
        respond(204)
        assertEquals(ApiResult.Success(Unit), api.putVouch(credential(), "dev_2", "c2ln"))
        val request = server.takeRequest()
        assertEquals("PUT /api/v1/crypto/vouches/dev_2", "${request.method} ${request.url.encodedPath}")
        assertEquals("""{"signature":"c2ln"}""", request.body?.utf8())
    }

    @Test
    fun pairingMessagesRoundTripAsBase64Url() = runTest {
        respond(204)
        assertEquals(ApiResult.Success(Unit), api.sendPairingMessage(credential(), "dev_2", byteArrayOf(-1, 0, 1)))
        val sent = server.takeRequest()
        assertEquals("POST /api/v1/crypto/pairing-messages", "${sent.method} ${sent.url.encodedPath}")
        assertEquals("""{"to":"dev_2","body":"_wAB"}""", sent.body?.utf8())

        respond(200, """{"messages":[{"from":"dev_2","body":"_wAB"},{"from":"dev_3","body":"!!"},{"from":"bad id","body":"AA"}]}""")
        val taken = (api.takePairingMessages(credential()) as ApiResult.Success).value
        assertEquals("GET /api/v1/crypto/pairing-messages", server.takeRequest().let { "${it.method} ${it.url.encodedPath}" })
        // Damaged bodies and odd sender IDs are dropped.
        assertEquals(1, taken.size)
        assertEquals("dev_2", taken[0].from)
        assertTrue(taken[0].body.contentEquals(byteArrayOf(-1, 0, 1)))
    }

    @Test
    fun envelopesAreSentListedAndAcknowledged() = runTest {
        respond(204)
        val id = ByteArray(16) { it.toByte() }
        assertEquals(ApiResult.Success(Unit), api.sendEnvelopes(credential(), id, 1_800_000_000L, listOf("dev_2" to byteArrayOf(-1, 0, 1))))
        val sent = server.takeRequest()
        assertEquals("POST /api/v1/crypto/envelopes", "${sent.method} ${sent.url.encodedPath}")
        assertEquals(
            """{"message_id":"AAECAwQFBgcICQoLDA0ODw","expires_at":1800000000,"envelopes":[{"to":"dev_2","body":"_wAB"}]}""",
            sent.body?.utf8(),
        )

        respond(
            200,
            """{"envelopes":[{"id":7,"from":"dev_2","message_id":"AAECAwQFBgcICQoLDA0ODw","expires_at":5,"body":"_wAB"},
                {"id":8,"from":"dev_3","message_id":"!!","expires_at":5,"body":"AA"}]}""",
        )
        val waiting = (api.waitingEnvelopes(credential()) as ApiResult.Success).value
        assertEquals(1, waiting.size)
        assertEquals(7L, waiting[0].id)
        assertTrue(waiting[0].messageId.contentEquals(id))
        assertTrue(waiting[0].body.contentEquals(byteArrayOf(-1, 0, 1)))
        server.takeRequest()

        respond(204)
        assertEquals(ApiResult.Success(Unit), api.ackEnvelope(credential(), 7))
        val ack = server.takeRequest()
        assertEquals("DELETE /api/v1/crypto/envelopes/7", "${ack.method} ${ack.url.encodedPath}")
    }
}
