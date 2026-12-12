package mby.selfpush.inbox

import java.time.LocalDate
import java.time.ZoneId
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.OutboxEntry
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.Sender

/** Which pushes the inbox shows: all of them, or those of one device or source. */
sealed interface InboxFilter {
    data object All : InboxFilter

    /** Sent from or to this phone. */
    data object ThisPhone : InboxFilter

    /** Sent from or to another device of the account. */
    data class Device(val id: String, val name: String) : InboxFilter

    /** Sent from the website. */
    data object Website : InboxFilter

    /** Sent by an automation token. */
    data object Automations : InboxFilter
}

/** The pushes of one day, newest first. */
data class InboxDay(val date: LocalDate, val items: List<InboxItem>)

internal object InboxFeed {
    /**
     * The filters worth offering for [items]: every device that sent or
     * received one of them, by its latest name, and the website and
     * automations when they sent any. All devices and this phone always show.
     */
    fun filters(items: List<InboxItem>, myDeviceId: String?): List<InboxFilter> {
        val devices = LinkedHashMap<String, String>()
        var website = false
        var automations = false
        // Newest first, so the first name seen is the device's current one.
        for (item in items) {
            val sender = item.push.sender
            when (sender.kind) {
                Sender.Kind.WEB -> website = true
                Sender.Kind.AUTOMATION -> automations = true
                Sender.Kind.DEVICE -> if (sender.deviceId != null && sender.deviceName != null) devices.putIfAbsent(sender.deviceId!!, sender.deviceName!!)
            }
            for (recipient in item.push.recipients) devices.putIfAbsent(recipient.deviceId, recipient.deviceName)
        }
        myDeviceId?.let(devices::remove)
        return buildList {
            add(InboxFilter.All)
            add(InboxFilter.ThisPhone)
            devices.entries.sortedBy { it.value.lowercase() }.forEach { add(InboxFilter.Device(it.key, it.value)) }
            if (website) add(InboxFilter.Website)
            if (automations) add(InboxFilter.Automations)
        }
    }

    fun matches(item: InboxItem, filter: InboxFilter, type: PushType? = null): Boolean {
        if (type != null && item.push.type != type) return false
        val push = item.push
        return when (filter) {
            InboxFilter.All -> true
            InboxFilter.ThisPhone -> item.sentByMe || item.receivedByMe
            is InboxFilter.Device ->
                (push.sender.kind == Sender.Kind.DEVICE && push.sender.deviceId == filter.id) || push.recipient(filter.id) != null
            InboxFilter.Website -> push.sender.kind == Sender.Kind.WEB
            InboxFilter.Automations -> push.sender.kind == Sender.Kind.AUTOMATION
        }
    }

    /** Queued pushes always originate here. Match their type and destination. */
    fun matches(entry: OutboxEntry, filter: InboxFilter, type: PushType? = null): Boolean =
        (type == null || entry.push.type == type) && when (filter) {
            InboxFilter.All, InboxFilter.ThisPhone -> true
            is InboxFilter.Device -> entry.target == SendTarget.AllDevices || (entry.target as? SendTarget.Device)?.id == filter.id
            InboxFilter.Website, InboxFilter.Automations -> false
        }

    /** Groups [items], already newest first, by the day they were sent in [zone]. */
    fun days(items: List<InboxItem>, zone: ZoneId): List<InboxDay> {
        val days = ArrayList<InboxDay>()
        var date: LocalDate? = null
        var current = ArrayList<InboxItem>()
        for (item in items) {
            val day = item.push.createdAt.atZone(zone).toLocalDate()
            if (day != date) {
                if (date != null) days += InboxDay(date, current)
                date = day
                current = ArrayList()
            }
            current += item
        }
        if (date != null) days += InboxDay(date, current)
        return days
    }
}
