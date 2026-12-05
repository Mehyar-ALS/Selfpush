package mby.selfpush.core.network

import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import mby.selfpush.core.model.DeliveryState
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.PushFile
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
    val attached = if (type == "file" && file != null) file.toModel() ?: return null else null
    return InboxPush(
        id = id,
        type = when {
            type == "link" && url != null -> PushType.LINK
            attached != null -> PushType.FILE
            else -> PushType.NOTE
        },
        title = title,
        body = body,
        url = url,
        createdAt = created,
        sender = when (sender.kind) {
            "device" -> Sender(Sender.Kind.DEVICE, sender.deviceId?.takeIf(String::isNotEmpty), sender.deviceName?.takeIf(String::isNotEmpty))
            // The token's name stands where a device's would.
            "automation" -> Sender(Sender.Kind.AUTOMATION, null, sender.name?.takeIf(String::isNotEmpty))
            else -> Sender(Sender.Kind.WEB, null, null)
        },
        recipients = recipients,
        file = attached,
    )
}

internal fun UploadJson.toModel(): Upload? {
    if (id.isBlank()) return null
    val state = UploadState.entries.firstOrNull { it.name.equals(state, ignoreCase = true) } ?: return null
    return Upload(id, state)
}

private fun FileJson.toModel(): PushFile? {
    if (id.isBlank() || size < 0) return null
    return PushFile(
        id = id,
        name = name.ifBlank { "file" },
        mediaType = mediaType.ifBlank { "application/octet-stream" },
        size = size,
        sha256 = sha256.lowercase(),
        expiresAt = parseTime(expiresAt) ?: return null,
        expired = expired,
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
