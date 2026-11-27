package io.selfpush.deliveryspike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EnrollmentTest {
    private val key = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    @Test
    fun parsesWebsiteEnrollmentLinks() {
        assertEquals(
            EnrollmentLink("https://selfpush.example.com", key),
            parseEnrollmentLink("selfpush://enroll?key=$key&server=https%3A%2F%2Fselfpush.example.com")
        )
        assertEquals(
            EnrollmentLink("http://192.168.1.10:8787", key),
            parseEnrollmentLink("selfpush://enroll?server=http%3A%2F%2F192.168.1.10%3A8787&key=${key.lowercase()}")
        )
    }

    @Test
    fun rejectsUnsafeOrMalformedEnrollmentLinks() {
        val server = "https%3A%2F%2Fselfpush.example.com"
        for (link in listOf(
            "https://enroll?key=$key&server=$server",
            "selfpush://other?key=$key&server=$server",
            "selfpush://enroll/path?key=$key&server=$server",
            "selfpush://enroll:1?key=$key&server=$server",
            "selfpush://enroll?key=$key&server=$server#x",
            "selfpush://enroll?key=$key&key=$key&server=$server",
            "selfpush://enroll?key=SHORT&server=$server",
            "selfpush://enroll?key=$key",
            "selfpush://enroll?key=$key&server=http%3A%2F%2Fexample.com",
            "selfpush://enroll?key=$key&server=%zz",
            "not a uri"
        )) {
            assertNull(link, parseEnrollmentLink(link))
        }
    }

    @Test
    fun normalizesTypedKeys() {
        val grouped = groupedEnrollmentKey(key)
        assertEquals("ABCD-EFGH-IJKL-MNOP-QRST-UVWX-YZ23-4567", grouped)
        assertEquals(key, normalizedEnrollmentKey(grouped.lowercase()))
        assertEquals(key, normalizedEnrollmentKey(" ABCD EFGH IJKL MNOP QRST UVWX YZ23 4567 "))
        assertNull(normalizedEnrollmentKey(key.drop(1)))
        assertNull(normalizedEnrollmentKey(key.dropLast(1) + "1"))
    }

    @Test
    fun normalizesServerAddresses() {
        assertEquals("https://selfpush.example.com", normalizedRelayUrl(" HTTPS://Selfpush.Example.com/ "))
        assertEquals("https://selfpush.example.com:8443", normalizedRelayUrl("https://selfpush.example.com:8443"))
        assertEquals("http://10.0.0.2:8787", normalizedRelayUrl("http://10.0.0.2:8787"))
        for (value in listOf(
            "http://example.com",
            "https://example.com/path",
            "https://example.com?x=1",
            "https://user@example.com",
            "ftp://example.com",
            "example.com"
        )) {
            assertNull(value, normalizedRelayUrl(value))
        }
    }

    @Test
    fun parsesExchangeResponses() {
        val body = """{"device":{"id":"dev_1","name":"Pixel"},"username":"alice","token":"t0ken","token_type":"Bearer"}"""
        assertEquals(EnrolledDevice("dev_1", "Pixel", "alice", "t0ken"), parseExchange(body))
        assertNull(parseExchange(body.replace("Bearer", "Basic")))
        assertNull(parseExchange(body.replace("t0ken", "t0 ken")))
        assertNull(parseExchange(body.replace("dev_1", "../dev")))
        assertNull(parseExchange("{}"))
        assertNull(parseExchange("not json"))
    }

    @Test
    fun readsApiErrors() {
        assertEquals(
            ApiError("DEVICE_REVOKED", "Device revoked"),
            apiError("""{"error":{"code":"DEVICE_REVOKED","message":"Device revoked"}}""")
        )
        assertNull(apiError("""{"ok":true}"""))
        assertNull(apiError("<html>"))
    }
}
