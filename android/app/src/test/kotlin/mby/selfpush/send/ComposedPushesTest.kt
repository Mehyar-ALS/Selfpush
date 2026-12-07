package mby.selfpush.send

import mby.selfpush.core.model.OutgoingFile
import mby.selfpush.core.model.PushType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposedPushesTest {
    private fun file(name: String) = OutgoingFile("/outbox/$name", name, "image/jpeg", 10, "00")

    @Test
    fun nothingWrittenSendsNothing() {
        assertTrue(composedPushes("", "  ", emptyList()).isEmpty())
    }

    @Test
    fun textBecomesANote() {
        val push = composedPushes("Groceries", "milk\neggs", emptyList()).single()
        assertEquals(PushType.NOTE, push.type)
        assertEquals("Groceries", push.title)
        assertEquals("milk\neggs", push.body)
    }

    @Test
    fun oneAddressBecomesALink() {
        val push = composedPushes("", "https://example.com/page", emptyList()).single()
        assertEquals(PushType.LINK, push.type)
        assertEquals("https://example.com/page", push.url)
    }

    @Test
    fun filesEachBecomeAPushWithTheTextOnTheFirst() {
        val pushes = composedPushes("Trip", "from Sunday", listOf(file("a.jpg"), file("b.jpg")))
        assertEquals(2, pushes.size)
        assertTrue(pushes.all { it.type == PushType.FILE })
        assertEquals("Trip", pushes[0].title)
        assertEquals("from Sunday", pushes[0].body)
        assertEquals("a.jpg", pushes[0].file?.name)
        assertEquals("", pushes[1].title)
        assertEquals("", pushes[1].body)
        assertEquals("b.jpg", pushes[1].file?.name)
        assertNull(pushes[1].url)
    }
}
