package mby.selfpush.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EnrollmentTest {
    private val key = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val server = "https%3A%2F%2Fselfpush.example.com"

    @Test
    fun parsesWebsiteEnrollmentLinks() {
        assertEquals(
            EnrollmentLink("https://selfpush.example.com", key),
            parseEnrollmentLink("selfpush://enroll?key=$key&server=$server"),
        )
        assertEquals(
            EnrollmentLink("http://192.168.1.10:8787", key),
            parseEnrollmentLink(
                "selfpush://enroll?server=http%3A%2F%2F192.168.1.10%3A8787&key=${key.lowercase()}",
                allowPrivateHttp = true,
            ),
        )
    }

    @Test
    fun rejectsUnsafeOrMalformedEnrollmentLinks() {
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
            "selfpush://enroll?key=$key&server=http%3A%2F%2F192.168.1.10",
            "selfpush://enroll?key=$key&server=%zz",
            "not a uri",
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
        assertEquals("https://selfpush.example.com", normalizedServerUrl(" HTTPS://Selfpush.Example.com/ "))
        assertEquals("https://selfpush.example.com", normalizedServerUrl("selfpush.example.com"))
        assertEquals("https://selfpush.example.com:8443", normalizedServerUrl("https://selfpush.example.com:8443"))
        assertEquals("http://10.0.2.2:8080", normalizedServerUrl("http://10.0.2.2:8080", allowPrivateHttp = true))
        for (value in listOf(
            "http://10.0.2.2:8080",
            "http://example.com",
            "https://example.com/path",
            "https://example.com?x=1",
            "https://user@example.com",
            "ftp://example.com",
            "",
        )) {
            assertNull(value, normalizedServerUrl(value))
        }
        assertNull(normalizedServerUrl("http://example.com", allowPrivateHttp = true))
    }
}
