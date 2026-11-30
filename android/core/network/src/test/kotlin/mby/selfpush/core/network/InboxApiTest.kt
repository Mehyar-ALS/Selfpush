package mby.selfpush.core.network

import java.time.Instant
import kotlinx.coroutines.test.runTest
import mby.selfpush.core.model.DeliveryState
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.Sender
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class InboxApiTest {
    private val server = MockWebServer()
    private val api = SelfpushApi(selfpushHttpClient())
    private lateinit var credential: DeviceCredential

    @Before
    fun start() {
        server.start()
        credential = DeviceCredential(server.url("/").toString().trimEnd('/'), "dev_1", "ABCDEFGHIJKLMNOPQRSTUVWXYZ")
    }

    @After
    fun stop() = server.close()

    private fun respond(code: Int, body: String) =
        server.enqueue(MockResponse.Builder().code(code).body(body).build())

    private fun pushJson(id: String, opened: String? = null) = """
        {"id":"$id","type":"link","title":"T $id","body":"B","url":"https://example.com/$id",
         "created_at":"2026-05-01T10:00:00.123456789+02:00",
         "sender":{"kind":"device","device_id":"dev_2","device_name":"Laptop"},
         "recipients":[{"device_id":"dev_1","device_name":"Phone","state":"sent","attempts":1,
           "sent_at":"2026-05-01T08:00:01Z","fetched_at":null,"opened_at":${opened?.let { "\"$it\"" } ?: "null"},
           "last_error":null,"future_field":true}],
         "future_field":1}
    """

    @Test
    fun listPushesParsesThePage() = runTest {
        respond(200, """{"pushes":[${pushJson("p2")},${pushJson("p1")}],"cursor":42,"has_more":true}""")

        val page = (api.listPushes(credential, before = "p3", limit = 2) as ApiResult.Success).value

        assertEquals(listOf("p2", "p1"), page.pushes.map { it.id })
        assertEquals(42L, page.cursor)
        assertTrue(page.hasMore)
        val push = page.pushes[0]
        assertEquals(PushType.LINK, push.type)
        assertEquals("https://example.com/p2", push.copyText)
        assertEquals(Instant.parse("2026-05-01T08:00:00.123456789Z"), push.createdAt)
        assertEquals(Sender(Sender.Kind.DEVICE, "dev_2", "Laptop"), push.sender)
        val me = push.recipient("dev_1")!!
        assertEquals(DeliveryState.SENT, me.state)
        assertNull(me.fetchedAt)
        val request = server.takeRequest()
        assertEquals("/api/v1/pushes?limit=2&before=p3", request.url.encodedPath + "?" + request.url.encodedQuery)
        assertEquals("Bearer ABCDEFGHIJKLMNOPQRSTUVWXYZ", request.headers["Authorization"])
    }

    @Test
    fun eventsAreReturnedInSequenceOrder() = runTest {
        respond(
            200,
            """{"events":[{"seq":7,"type":"push.updated","push":${pushJson("p1", opened = "2026-05-01T09:00:00Z")}},
                         {"seq":5,"type":"push.created","push":${pushJson("p1")}}],"cursor":7,"has_more":false}""",
        )

        val page = (api.events(credential, 4) as ApiResult.Success).value

        assertEquals(listOf(null, Instant.parse("2026-05-01T09:00:00Z")), page.pushes.map { it.recipient("dev_1")!!.openedAt })
        assertEquals(7L, page.cursor)
        assertEquals("cursor=4", server.takeRequest().url.encodedQuery)
    }

    @Test
    fun expiredCursorIsAnHttpError() = runTest {
        respond(410, """{"error":{"code":"CURSOR_EXPIRED","message":"reload"}}""")

        assertEquals(ApiResult.HttpError(410, "CURSOR_EXPIRED", "reload"), api.events(credential, 1))
    }

    @Test
    fun unknownValuesFallBackButBrokenOnesAreRejected() = runTest {
        respond(200, pushJson("p1").replace("\"link\"", "\"poll\"").replace("\"sent\"", "\"queued\""))
        val push = (api.getPush(credential, "p1") as ApiResult.Success).value
        assertEquals(PushType.NOTE, push.type)
        assertEquals(DeliveryState.PENDING, push.recipients.single().state)

        respond(200, pushJson("p1").replace("2026-05-01T08:00:01Z", "yesterday"))
        assertTrue(api.getPush(credential, "p1") is ApiResult.InvalidResponse)
    }

    @Test
    fun markOpenedPostsAndReturnsThePush() = runTest {
        respond(200, pushJson("p1", opened = "2026-05-01T09:00:00Z"))

        val push = (api.markOpened(credential, "p1") as ApiResult.Success).value

        assertEquals(Instant.parse("2026-05-01T09:00:00Z"), push.recipient("dev_1")!!.openedAt)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/pushes/p1/opened", request.url.encodedPath)
    }

    @Test
    fun liveSignalsOnConnectAndEachChange() = runTest {
        respond(200, "retry: 5000\n: connected\n\nevent: changed\ndata: {}\n\n: ping\n\nevent: changed\r\ndata: {}\r\n\r\n")
        var signals = 0

        val result = api.live(credential) { signals++ }

        assertEquals(ApiResult.Success(Unit), result)
        assertEquals(3, signals)
        assertEquals("text/event-stream", server.takeRequest().headers["Accept"])
    }

    @Test
    fun liveReportsRefusedStreams() = runTest {
        respond(429, """{"error":{"code":"TOO_MANY_STREAMS","message":"close one"}}""")
        var signals = 0

        assertEquals(ApiResult.HttpError(429, "TOO_MANY_STREAMS", "close one"), api.live(credential) { signals++ })
        assertEquals(0, signals)
    }
}
