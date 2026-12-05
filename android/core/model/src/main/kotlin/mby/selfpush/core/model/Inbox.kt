package mby.selfpush.core.model

import java.time.Instant

enum class PushType { NOTE, LINK, FILE }

/** Who created a push: the website, or one of the user's devices. */
data class Sender(
    val kind: Kind,
    /** Empty when the sender is the website, an automation token, or a device that has since been removed. */
    val deviceId: String?,
    /** The device's name, or the automation token's name. */
    val deviceName: String?,
) {
    enum class Kind { WEB, DEVICE, AUTOMATION }
}

enum class DeliveryState { PENDING, SENT, FAILED, NO_ENDPOINT }

data class Recipient(
    val deviceId: String,
    val deviceName: String,
    val state: DeliveryState,
    val attempts: Int,
    val sentAt: Instant?,
    val fetchedAt: Instant?,
    val openedAt: Instant?,
    val lastError: String?,
)

/** A push as the server last described it. */
data class InboxPush(
    val id: String,
    val type: PushType,
    val title: String,
    val body: String,
    val url: String?,
    val createdAt: Instant,
    val sender: Sender,
    val recipients: List<Recipient>,
    /** Set for file pushes only. */
    val file: PushFile? = null,
) {
    fun recipient(deviceId: String): Recipient? = recipients.firstOrNull { it.deviceId == deviceId }

    /** The text Copy puts on the clipboard: the link for links, the body for notes and files. */
    val copyText: String
        get() = if (type == PushType.LINK && url != null) url else body
}

/**
 * The file of a file push. The server keeps its content until [expiresAt];
 * after that, or once [expired] is set, only the description is left.
 */
data class PushFile(
    val id: String,
    val name: String,
    /** What the sender said the file is. The server does not check it, so it is only a hint. */
    val mediaType: String,
    val size: Long,
    /** Lowercase hex; a download is kept only if it matches. */
    val sha256: String,
    val expiresAt: Instant,
    val expired: Boolean,
) {
    fun availableAt(now: Instant): Boolean = !expired && now.isBefore(expiresAt)
}

/** A push seen from this device. */
data class InboxItem(
    val push: InboxPush,
    val receivedByMe: Boolean,
    val sentByMe: Boolean,
    /** Received here and not opened yet, counting opens still waiting to reach the server. */
    val unread: Boolean,
) {
    companion object {
        fun of(push: InboxPush, myDeviceId: String, openPending: Boolean): InboxItem {
            val me = push.recipient(myDeviceId)
            return InboxItem(
                push = push,
                receivedByMe = me != null,
                sentByMe = push.sender.kind == Sender.Kind.DEVICE && push.sender.deviceId == myDeviceId,
                unread = me != null && me.openedAt == null && !openPending,
            )
        }
    }
}
