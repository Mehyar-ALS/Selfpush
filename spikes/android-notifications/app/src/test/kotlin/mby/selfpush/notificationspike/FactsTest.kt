package mby.selfpush.notificationspike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FactsTest {
    private val own = "mby.selfpush.notificationspike"

    private fun seen(packageName: String) = Seen(
        packageName = packageName,
        key = "0|$packageName|7|chat-with-alice|10123",
        title = "Alice",
        text = "See you at 6",
        ongoing = false,
        groupSummary = false,
        visibility = 0,
        category = "msg",
        actions = listOf(SeenAction("Reply to Alice", 1, 1), SeenAction("Mark read", 0, 2)),
    )

    @Test
    fun anotherAppsContentIsNeverLogged() {
        val line = Facts.describe(seen("com.example.chat"), own)
        for (secret in listOf("Alice", "See you", "chat-with-alice", "Reply to")) {
            assertFalse("$secret leaked: $line", line.contains(secret))
        }
        assertTrue(line, line.contains("title=5 chars"))
        assertTrue(line, line.contains("text=12 chars"))
        assertTrue(line, line.contains("actions=[reply+input, mark-read]"))
        assertTrue(line, line.contains("vis=private"))
    }

    @Test
    fun syntheticContentIsShown() {
        for (pkg in listOf(own, Facts.SHELL_PACKAGE)) {
            val line = Facts.describe(seen(pkg), own)
            assertTrue(line, line.contains("text=\"See you at 6\""))
            assertTrue(line, line.contains("\"Reply to Alice\"+input"))
        }
    }

    @Test
    fun keyTagsAreStableAndShort() {
        assertEquals(Facts.keyTag("a"), Facts.keyTag("a"))
        assertEquals(8, Facts.keyTag("a").length)
        assertFalse(Facts.keyTag("a") == Facts.keyTag("b"))
    }
}
