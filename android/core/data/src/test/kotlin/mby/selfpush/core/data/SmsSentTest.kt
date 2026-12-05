package mby.selfpush.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sent texts Android 17 hides from this app's own reads still show in answers. */
class SmsSentTest {
    private val anna = SmsConversation(7, "+4915100000000", "Anna", "Hi", at = 1_000, sim = 1)
    private val ben = SmsConversation(8, "+447700900000", "Ben", "Yo", at = 2_000)

    @Test
    fun newerSentTextBecomesTheLastMessage() {
        val sent = listOf(SentSms("a", 7, anna.address, "On my way", at = 5_000, sim = 2))
        val found = SmsBrowse.withSent(listOf(ben, anna), sent) { null }
        assertEquals(listOf(7L, 8L), found.map { it.thread })
        assertEquals(anna.copy(snippet = "On my way", at = 5_000, mine = true, sim = 2), found[0])
    }

    @Test
    fun olderSentTextLeavesTheConversation() {
        val sent = listOf(SentSms("a", 7, anna.address, "Earlier", at = 500))
        assertEquals(listOf(ben, anna), SmsBrowse.withSent(listOf(ben, anna), sent) { null })
    }

    @Test
    fun sentTextToANewNumberAddsItsConversation() {
        val sent = listOf(SentSms("a", 9, "+491520000000", "Hello", at = 3_000))
        val found = SmsBrowse.withSent(listOf(ben, anna), sent) { "Cara" }
        assertEquals(SmsConversation(9, "+491520000000", "Cara", "Hello", at = 3_000, mine = true), found[0])
        assertEquals(3, found.size)
    }

    @Test
    fun sentTextsJoinTheirConversationNewestFirst() {
        val stored = listOf(SmsMessage(1, "Hi", at = 1_000))
        val sent = listOf(
            SentSms("a", 7, anna.address, "First", at = 2_000, outcome = SmsOutcome.SENT),
            SentSms("b", 7, anna.address, "Second", at = 3_000),
            SentSms("c", 7, anna.address, "Lost", at = 4_000, outcome = SmsOutcome.FAILED),
            SentSms("d", 8, ben.address, "Elsewhere", at = 5_000),
        )
        val found = SmsBrowse.withSent(stored, sent, thread = 7, before = null)
        assertEquals(listOf("Lost", "Second", "First", "Hi"), found.map { it.text })
        assertEquals(
            listOf(SmsMessageState.FAILED, SmsMessageState.SENDING, SmsMessageState.SENT, SmsMessageState.RECEIVED),
            found.map { it.state },
        )
        assertTrue(found.take(3).all { it.id < 0 })
    }

    @Test
    fun sentTextAndroidShowsIsNotRepeated() {
        val stored = listOf(SmsMessage(1, "On my way", at = 5_400, state = SmsMessageState.SENT))
        val sent = listOf(SentSms("a", 7, anna.address, "On my way", at = 5_000, outcome = SmsOutcome.SENT))
        assertEquals(stored, SmsBrowse.withSent(stored, sent, thread = 7, before = null))
    }

    @Test
    fun olderPagesGetOnlyOlderSentTexts() {
        val sent = listOf(
            SentSms("a", 7, anna.address, "Old", at = 1_000),
            SentSms("b", 7, anna.address, "New", at = 9_000),
        )
        assertEquals(listOf("Old"), SmsBrowse.withSent(emptyList(), sent, thread = 7, before = 5_000).map { it.text })
    }
}
