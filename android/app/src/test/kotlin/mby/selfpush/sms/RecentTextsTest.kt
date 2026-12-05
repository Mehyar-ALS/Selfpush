package mby.selfpush.sms

import mby.selfpush.core.data.SmsConversation
import mby.selfpush.core.data.SmsMessage
import mby.selfpush.core.data.SmsText
import org.junit.Assert.assertEquals
import org.junit.Test

class RecentTextsTest {
    private val anna1 = SmsText(id = "1", address = "+491", name = "Anna", text = "first", at = 10, sim = 1)
    private val ben = SmsText(id = "2", address = "+492", text = "hello", at = 20)
    private val anna2 = SmsText(id = "3", address = "+491", name = "Anna", text = "second", at = 30, sim = 2)

    @Test
    fun oneRowPerSenderWithTheirNewestText() {
        assertEquals(
            listOf(
                SmsConversation(UNKNOWN_THREAD, "+491", "Anna", "second", 30, sim = 2),
                SmsConversation(UNKNOWN_THREAD, "+492", null, "hello", 20),
            ),
            recentConversations(listOf(anna1, ben, anna2)),
        )
    }

    @Test
    fun aConversationShowsOnlyItsSendersTextsNewestFirst() {
        assertEquals(
            listOf(SmsMessage(-1, "second", 30, sim = 2), SmsMessage(-2, "first", 10, sim = 1)),
            recentMessages(listOf(anna1, ben, anna2), "+491"),
        )
    }
}
