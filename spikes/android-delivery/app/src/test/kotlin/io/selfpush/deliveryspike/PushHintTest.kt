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
            assertEquals(
                PushHint(HintKind.ITEM, "ZGVsaXZlcnktdGVzdC0wMQ"),
                hintFromPush(PushMessage(payload, decrypted))
            )
        }
    }

    @Test
    fun acceptsServerNoteHints() {
        val payload = """{"push_id":"ztkI1recwoIl77X6tQBtMg"}""".toByteArray()
        assertEquals(PushHint(HintKind.PUSH, "ztkI1recwoIl77X6tQBtMg"), hintFromPush(PushMessage(payload, false)))
    }

    @Test
    fun rejectsMalformedOrInvalidItemHints() {
        for (payload in listOf(
            "not json",
            "{}",
            """{"item_id":"../not-an-item"}""",
            """{"item_id":1234567890123456789012}""",
            """{"push_id":"../not-a-push-id-at-all"}""",
            """{"push_id":null,"item_id":"ZGVsaXZlcnktdGVzdC0wMQ"}"""
        )) {
            for (decrypted in listOf(false, true)) {
                assertNull(hintFromPush(PushMessage(payload.toByteArray(), decrypted)))
            }
        }
    }
}
