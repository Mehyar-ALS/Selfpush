package io.selfpush.deliveryspike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.unifiedpush.android.connector.data.PushMessage

class PushHintTest {
    @Test
    fun acceptsPlaintextAndDecryptedItemHints() {
        val payload = """{"item_id":"ZGVsaXZlcnktdGVzdC0wMQ"}""".toByteArray()
        for (decrypted in listOf(false, true)) {
            assertEquals("ZGVsaXZlcnktdGVzdC0wMQ", itemIdFromPush(PushMessage(payload, decrypted)))
        }
    }

    @Test
    fun rejectsMalformedOrInvalidItemHints() {
        for (payload in listOf(
            "not json",
            "{}",
            """{"item_id":"../not-an-item"}""",
            """{"item_id":1234567890123456789012}"""
        )) {
            for (decrypted in listOf(false, true)) {
                assertNull(itemIdFromPush(PushMessage(payload.toByteArray(), decrypted)))
            }
        }
    }
}
