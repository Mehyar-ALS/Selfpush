package mby.selfpush.core.network

import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import mby.selfpush.core.model.DeliveryState
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.Recipient
import mby.selfpush.core.model.Sender

/**
 * Maps the server's JSON to the model, or null when a required field is
 * unusable. Values this app version doesn't know (a new push type or delivery
 * state) fall back to a safe default instead, so a newer server can't stall sync.
 */
internal fun PushJson.toModel(): InboxPush? {
    if (id.isBlank()) return null
    val created = parseTime(createdAt) ?: return null
    val recipients = recipients.map { it.toModel() ?: return null }
    return InboxPush(
        id = id,
        type = if (type == "link" && url != null) PushType.LINK else PushType.NOTE,
        title = title,
        body = body,
        url = url,
        createdAt = created,
        sender = Sender(
            kind = if (sender.kind == "device") Sender.Kind.DEVICE else Sender.Kind.WEB,
            deviceId = sender.deviceId?.takeIf(String::isNotEmpty),
            deviceName = sender.deviceName?.takeIf(String::isNotEmpty),
        ),
        recipients = recipients,
    )
}

private fun RecipientJson.toModel(): Recipient? {
    if (deviceId.isBlank()) return null
    return Recipient(
        deviceId = deviceId,
        deviceName = deviceName,
        state = when (state) {
            "sent" -> DeliveryState.SENT
            "failed" -> DeliveryState.FAILED
            "no_endpoint" -> DeliveryState.NO_ENDPOINT
            else -> DeliveryState.PENDING
        },
        attempts = attempts,
        sentAt = sentAt?.let { parseTime(it) ?: return null },
        fetchedAt = fetchedAt?.let { parseTime(it) ?: return null },
        openedAt = openedAt?.let { parseTime(it) ?: return null },
        lastError = lastError,
    )
}

/** RFC 3339 with any offset; java.time's Instant.parse rejects offsets before API 33. */
private fun parseTime(value: String): Instant? = try {
    OffsetDateTime.parse(value).toInstant()
} catch (_: DateTimeParseException) {
    null
}
