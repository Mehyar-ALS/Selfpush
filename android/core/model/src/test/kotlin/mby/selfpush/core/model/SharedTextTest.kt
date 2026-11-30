package mby.selfpush.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedTextTest {
    private fun link(title: String, url: String, body: String = "") = OutgoingPush(PushType.LINK, title, body, url)

    private fun note(title: String, body: String) = OutgoingPush(PushType.NOTE, title, body, null)

    @Test
    fun aSharedPageBecomesALinkTitledWithTheSubject() {
        assertEquals(
            link("Example Domain", "https://example.com/a?b=1"),
            parseSharedText(" https://example.com/a?b=1\n", "Example  Domain"),
        )
    }

    @Test
    fun wordsAroundTheOnlyLinkAreKept() {
        assertEquals(
            link("", "https://example.com/watch?v=1", "Look at this: https://example.com/watch?v=1."),
            parseSharedText("Look at this: https://example.com/watch?v=1.", null),
        )
        assertEquals(
            link("A video", "https://en.wikipedia.org/wiki/Kotlin_(language)"),
            parseSharedText("A video\nhttps://en.wikipedia.org/wiki/Kotlin_(language)", "A video"),
        )
        assertEquals(link("", "https://example.com/x"), parseSharedText("(https://example.com/x)", null))
    }

    @Test
    fun anythingElseIsANote() {
        assertEquals(note("Shopping", "milk\neggs"), parseSharedText("milk\r\neggs", "Shopping"))
        assertEquals(
            note("", "https://a.example and https://b.example"),
            parseSharedText("https://a.example and https://b.example", null),
        )
        assertEquals(note("", "ftp://example.com/file"), parseSharedText("ftp://example.com/file", ""))
        assertEquals(note("", "https://user:pw@example.com/"), parseSharedText("https://user:pw@example.com/", null))
        assertEquals(note("", "Only a subject"), parseSharedText("  ", "Only a subject"))
        assertNull(parseSharedText(null, " \n"))
    }

    @Test
    fun theSameLinkTwiceIsStillALink() {
        assertEquals(
            link("", "https://example.com/", "https://example.com/ and https://example.com/"),
            parseSharedText("https://example.com/ and https://example.com/", null),
        )
    }

    @Test
    fun titlesFollowTheServersRules() {
        val title = parseSharedText("x", "a\tb\u200Bc " + "é".repeat(300))!!.title
        assertTrue(title.startsWith("a b c "))
        assertEquals(PushLimits.MAX_TITLE, title.codePointCount(0, title.length))
    }

    @Test
    fun overlongBodiesAreFlagged() {
        assertFalse(parseSharedText("a".repeat(PushLimits.MAX_BODY), null)!!.tooLong)
        assertTrue(parseSharedText("a".repeat(PushLimits.MAX_BODY + 1), null)!!.tooLong)
        assertEquals(PushType.NOTE, parseSharedText("https://example.com/" + "a".repeat(PushLimits.MAX_URL), null)!!.type)
    }
}
