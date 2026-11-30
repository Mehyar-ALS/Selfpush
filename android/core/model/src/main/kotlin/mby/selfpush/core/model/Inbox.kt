package mby.selfpush.core.model

import java.time.Instant

enum class PushType { NOTE, LINK }

/** Who created a push: the website, or one of the user's devices. */
data class Sender(
    val kind: Kind,
    /** Empty when the sender is the website, or a device that has since been removed. */
    val deviceId: String?,
    val deviceName: String?,
) {
    enum class Kind { WEB, DEVICE }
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
) {
    fun recipient(deviceId: String): Recipient? = recipients.firstOrNull { it.deviceId == deviceId }

    /** The text Copy puts on the clipboard: the link for links, the body for notes. */
    val copyText: String
        get() = if (type == PushType.LINK && url != null) url else body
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
