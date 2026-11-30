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
}
