package mby.selfpush.inbox

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import mby.selfpush.core.model.DeliveryState
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.OutboxEntry
import mby.selfpush.core.model.OutboxState
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.Recipient
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.Sender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InboxFeedTest {
    private val me = "me"

    private fun recipient(id: String, name: String) = Recipient(id, name, DeliveryState.SENT, 1, null, null, null)

    private fun item(
        id: String,
        at: String,
        sender: Sender,
        vararg to: Recipient,
    ): InboxItem = InboxItem.of(
        InboxPush(id, PushType.NOTE, "", "hi", null, Instant.parse(at), sender, to.toList()),
        me,
    )

    private val samsung = Sender(Sender.Kind.DEVICE, "s20", "Galaxy S20")
    private val fromMe = Sender(Sender.Kind.DEVICE, me, "Pixel 9")

    private val items = listOf(
        item("a", "2026-12-05T18:00:00Z", samsung, recipient(me, "Pixel 9")),
        item("b", "2026-12-05T09:00:00Z", fromMe, recipient("s20", "Galaxy S20 old name"), recipient("tab", "Tablet")),
        item("c", "2026-12-04T23:30:00Z", Sender(Sender.Kind.WEB, null, null), recipient(me, "Pixel 9")),
        item("d", "2026-12-03T12:00:00Z", Sender(Sender.Kind.AUTOMATION, null, "CI"), recipient("tab", "Tablet")),
    )

    @Test
    fun offersEveryDeviceByItsNewestNameAndOnlySourcesThatSent() {
        assertEquals(
            listOf(
                InboxFilter.All,
                InboxFilter.ThisPhone,
                InboxFilter.Device("s20", "Galaxy S20"),
                InboxFilter.Device("tab", "Tablet"),
                InboxFilter.Website,
                InboxFilter.Automations,
            ),
            InboxFeed.filters(items, me),
        )
        assertEquals(listOf(InboxFilter.All, InboxFilter.ThisPhone), InboxFeed.filters(emptyList(), me))
    }

    @Test
    fun deviceFilterKeepsPushesFromAndToIt() {
        fun shown(filter: InboxFilter) = items.filter { InboxFeed.matches(it, filter) }.map { it.push.id }
        assertEquals(listOf("a", "b", "c", "d"), shown(InboxFilter.All))
        assertEquals(listOf("a", "b"), shown(InboxFilter.Device("s20", "Galaxy S20")))
        assertEquals(listOf("b", "d"), shown(InboxFilter.Device("tab", "Tablet")))
        assertEquals(listOf("a", "b", "c"), shown(InboxFilter.ThisPhone))
        assertEquals(listOf("c"), shown(InboxFilter.Website))
        assertEquals(listOf("d"), shown(InboxFilter.Automations))
    }

    @Test
    fun outboxEntriesMatchTheirTarget() {
        fun entry(target: SendTarget) =
            OutboxEntry("k", OutgoingPush(PushType.NOTE, "", "hi", null), target, OutboxState.PENDING, null, Instant.EPOCH)
        val toAll = entry(SendTarget.AllDevices)
        val toTablet = entry(SendTarget.Device("tab", "Tablet"))
        val samsung = InboxFilter.Device("s20", "Galaxy S20")
        assertTrue(InboxFeed.matches(toAll, samsung))
        assertFalse(InboxFeed.matches(toTablet, samsung))
        assertTrue(InboxFeed.matches(toTablet, InboxFilter.ThisPhone))
        assertFalse(InboxFeed.matches(toAll, InboxFilter.Website))
    }

    @Test
    fun contentTypeNarrowsTheSelectedSource() {
        val note = items.first()
        val link = note.copy(push = note.push.copy(type = PushType.LINK, url = "https://example.org"))
        assertTrue(InboxFeed.matches(link, InboxFilter.ThisPhone, PushType.LINK))
        assertFalse(InboxFeed.matches(note, InboxFilter.ThisPhone, PushType.LINK))
        assertFalse(InboxFeed.matches(link, InboxFilter.Website, PushType.LINK))
        assertTrue(InboxFeed.matches(note, InboxFilter.ThisPhone, null))
    }

    @Test
    fun pendingPushesRespectBothFilters() {
        val pending = OutboxEntry(
            "k", OutgoingPush(PushType.NOTE, "", "hi", null),
            SendTarget.Device("tab", "Tablet"), OutboxState.PENDING, null, Instant.EPOCH,
        )
        assertTrue(InboxFeed.matches(pending, InboxFilter.All, PushType.NOTE))
        assertFalse(InboxFeed.matches(pending, InboxFilter.All, PushType.FILE))
        assertFalse(InboxFeed.matches(pending, InboxFilter.Website, PushType.NOTE))
    }

    @Test
    fun groupsByLocalDay() {
        val berlin = ZoneId.of("Europe/Berlin")
        // 23:30 UTC on the 4th is already the 5th in Berlin.
        assertEquals(
            listOf(LocalDate.of(2026, 12, 5) to listOf("a", "b", "c"), LocalDate.of(2026, 12, 3) to listOf("d")),
            InboxFeed.days(items, berlin).map { it.date to it.items.map { item -> item.push.id } },
        )
        assertEquals(3, InboxFeed.days(items, ZoneOffset.UTC).size)
    }
}
