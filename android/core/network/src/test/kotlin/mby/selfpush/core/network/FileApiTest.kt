package mby.selfpush.core.network

import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import kotlinx.coroutines.test.runTest
import mby.selfpush.core.model.OutgoingFile
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.PushFile
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.SendTarget
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val HELLO_SHA256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"

class FileApiTest {
    private val server = MockWebServer()
    private val api = SelfpushApi(selfpushHttpClient())
    private lateinit var credential: DeviceCredential
    private val hello = PushFile("att_1", "hello.txt", "text/plain", 5, HELLO_SHA256, Instant.parse("2026-06-01T00:00:00Z"), false)

    @Before
    fun start() {
        server.start()
        credential = DeviceCredential(server.url("/").toString().trimEnd('/'), "dev_1", "ABCDEFGHIJKLMNOPQRSTUVWXYZ")
    }

    @After
    fun stop() = server.close()

    private fun respond(code: Int, body: String) =
        server.enqueue(MockResponse.Builder().code(code).body(body).build())

    private fun upload(state: String) =
        """{"id":"upl_1","file_name":"hello.txt","media_type":"text/plain","size":5,"state":"$state",
            "expires_at":"2026-05-02T10:00:00Z","content_url":"/api/v1/uploads/upl_1/content"}"""

    @Test
    fun uploadReservesSendsAndCompletes() = runTest {
        val content = File.createTempFile("upload", ".txt").apply { deleteOnExit(); writeText("hello") }
        val file = OutgoingFile(content.path, "hello.txt", "text/plain", 5, HELLO_SHA256)
        respond(201, upload("reserved"))
        respond(200, upload("uploaded"))
        respond(200, upload("complete"))

        assertEquals(ApiResult.Success(Upload("upl_1", UploadState.RESERVED)), api.reserveUpload(credential, file))
        assertEquals(ApiResult.Success(Upload("upl_1", UploadState.UPLOADED)), api.putUploadContent(credential, "upl_1", content))
        assertEquals(ApiResult.Success(Upload("upl_1", UploadState.COMPLETE)), api.completeUpload(credential, "upl_1", HELLO_SHA256))

        server.takeRequest().let {
            assertEquals("POST /api/v1/uploads", "${it.method} ${it.url.encodedPath}")
            assertEquals("""{"file_name":"hello.txt","media_type":"text/plain","size":5}""", it.body?.utf8())
        }
        server.takeRequest().let {
            assertEquals("PUT /api/v1/uploads/upl_1/content", "${it.method} ${it.url.encodedPath}")
            assertEquals("application/octet-stream", it.headers["Content-Type"])
            assertEquals("hello", it.body?.utf8())
        }
        server.takeRequest().let {
            assertEquals("POST /api/v1/uploads/upl_1/completion", "${it.method} ${it.url.encodedPath}")
            assertEquals("""{"sha256":"$HELLO_SHA256"}""", it.body?.utf8())
        }
    }

    @Test
    fun uploadRefusalsKeepTheServersReason() = runTest {
        val content = File.createTempFile("upload", ".txt").apply { deleteOnExit(); writeText("hello") }
        respond(409, """{"error":{"code":"UPLOAD_EXPIRED","message":"Reserve it again."}}""")

        assertEquals(ApiResult.HttpError(409, "UPLOAD_EXPIRED", "Reserve it again."), api.putUploadContent(credential, "upl_1", content))
    }

    @Test
    fun filePushCarriesItsUploadAndAttachment() = runTest {
        respond(
            201,
            """{"id":"p1","type":"file","title":"","body":"see this","created_at":"2026-05-01T10:00:00Z",
                "sender":{"kind":"device","device_id":"dev_1","device_name":"Phone"},"recipients":[],
                "file":{"id":"att_1","name":"hello.txt","media_type":"text/plain","size":5,"sha256":"${HELLO_SHA256.uppercase()}",
                        "expires_at":"2026-06-01T02:00:00+02:00","expired":false,"content_url":"/api/v1/attachments/att_1/content"}}""",
        )
        val push = OutgoingPush(PushType.FILE, "", "see this", null, OutgoingFile("/x", "hello.txt", "text/plain", 5, HELLO_SHA256))

        val created = (api.createPush(credential, "key-1", push, SendTarget.AllDevices, uploadId = "upl_1") as ApiResult.Success).value

        assertEquals(PushType.FILE, created.type)
        assertEquals(hello, created.file)
        assertEquals(
            """{"type":"file","title":"","body":"see this","all_devices":true,"upload_id":"upl_1"}""",
            server.takeRequest().body?.utf8(),
        )
    }

    @Test
    fun downloadWritesACheckedFile() = runTest {
        respond(200, "hello")
        val out = ByteArrayOutputStream()

        assertEquals(ApiResult.Success(Unit), api.downloadAttachment(credential, hello, out))

        assertEquals("hello", out.toString(Charsets.UTF_8))
        server.takeRequest().let {
            assertEquals("/api/v1/attachments/att_1/content", it.url.encodedPath)
            assertEquals("Bearer ABCDEFGHIJKLMNOPQRSTUVWXYZ", it.headers["Authorization"])
        }
    }

    @Test
    fun downloadRejectsContentThatDoesNotMatch() = runTest {
        for ((body, reason) in listOf("hel" to "ended early", "hello!" to "larger", "jello" to "damaged")) {
            respond(200, body)
            val result = api.downloadAttachment(credential, hello, ByteArrayOutputStream())
            assertTrue("$body: $result", result is ApiResult.InvalidResponse && reason in result.reason)
        }
    }

    @Test
    fun expiredDownloadIsGone() = runTest {
        respond(410, """{"error":{"code":"ATTACHMENT_EXPIRED","message":"This file has expired."}}""")
        val out = ByteArrayOutputStream()

        assertEquals(ApiResult.HttpError(410, "ATTACHMENT_EXPIRED", "This file has expired."), api.downloadAttachment(credential, hello, out))
        assertFalse(out.size() > 0)
    }
}