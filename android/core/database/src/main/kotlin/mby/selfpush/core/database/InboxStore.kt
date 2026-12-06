package mby.selfpush.core.database

import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import mby.selfpush.core.model.DeliveryState
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.OutboxEntry
import mby.selfpush.core.model.OutboxState
import mby.selfpush.core.model.OutgoingFile
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.PushFile
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.Recipient
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.Sender

/** A push plus what only this phone knows about it. */
data class StoredPush(val push: InboxPush, val notified: Boolean)

/** The phone's copy of the inbox and the event cursor it is current to. */
interface InboxStore {
    /** Newest first. */
    fun observeAll(): Flow<List<StoredPush>>

    fun observe(id: String): Flow<StoredPush?>

    /** Null until the first full load. */
    suspend fun cursor(): Long?

    /** Applies an event page if [expectedCursor] is still current; see [InboxDao.applyEvents]. */
    suspend fun applyEvents(expectedCursor: Long, pushes: List<InboxPush>, deleted: List<String>, nextCursor: Long): Boolean

    suspend fun replaceAll(pushes: List<InboxPush>, cursor: Long)

    suspend fun upsert(push: InboxPush)

    suspend fun delete(id: String)

    suspend fun toNotify(deviceId: String): List<InboxPush>

    suspend fun markNotified(id: String)

    suspend fun unfetched(deviceId: String): List<String>

    /** Removes [id] from this phone's inbox; with [deleteAfter], the server deletes it for every device then. */
    suspend fun hide(id: String, deleteAfter: Instant? = null)

    /** Puts [id] back, cancelling a delete the server was not asked for yet. */
    suspend fun unhide(id: String)

    /** Pushes whose delete for every device is due at [now]. */
    suspend fun dueDeletes(now: Instant): List<String>

    suspend fun deleteSent(id: String)

    /** When the newest push here was sent, by the server's clock; null with no pushes. */
    suspend fun newestCreatedAt(): Instant?

    /** Removes every push sent at or before [through] from this phone's inbox. */
    suspend fun hideThrough(through: Instant)

    /** Asks the server to delete, for every device, the pushes sent at or before [until]. */
    suspend fun requestClear(until: Instant)

    suspend fun clearUntil(): Instant?

    suspend fun clearSent(until: Instant)

    /** Sends not yet confirmed by the server, newest first. */
    fun observeOutbox(): Flow<List<OutboxEntry>>

    suspend fun addToOutbox(entry: OutboxEntry)

    /** Pending and in-flight sends, oldest first. */
    suspend fun unsent(): List<OutboxEntry>

    suspend fun setOutboxState(key: String, state: OutboxState, error: String? = null)

    /** Records the server's upload for a file send, or forgets it once it expired. */
    suspend fun setUploadId(key: String, uploadId: String?)

    /** The local copies that outbox entries still need. */
    suspend fun outboxFiles(): Set<String>

    suspend fun completeSend(key: String, push: InboxPush)

    suspend fun removeFromOutbox(key: String)

    /** Forgets everything, including unsent pushes. */
    suspend fun clear()
}

@Singleton
class RoomInboxStore @Inject constructor(private val dao: InboxDao) : InboxStore {
    override fun observeAll() = dao.observeAll().map { rows -> rows.map { it.toStored() } }

    override fun observe(id: String) = dao.observe(id).map { it?.toStored() }

    override suspend fun cursor() = dao.cursor()

    override suspend fun applyEvents(expectedCursor: Long, pushes: List<InboxPush>, deleted: List<String>, nextCursor: Long) =
        dao.applyEvents(expectedCursor, pushes.map { it.toEntity() }, deleted, nextCursor)

    override suspend fun replaceAll(pushes: List<InboxPush>, cursor: Long) =
        dao.replaceAll(pushes.map { it.toEntity() }, cursor)

    override suspend fun upsert(push: InboxPush) = dao.upsert(push.toEntity())

    override suspend fun delete(id: String) = dao.delete(id)

    override suspend fun toNotify(deviceId: String) = dao.toNotify(deviceId).map { it.toModel() }

    override suspend fun markNotified(id: String) = dao.markNotified(id)

    override suspend fun unfetched(deviceId: String) = dao.unfetched(deviceId)

    override suspend fun hide(id: String, deleteAfter: Instant?) = dao.hide(id, deleteAfter?.toEpochMilli())

    override suspend fun unhide(id: String) = dao.unhide(id)

    override suspend fun dueDeletes(now: Instant) = dao.dueDeletes(now.toEpochMilli())

    override suspend fun deleteSent(id: String) = dao.deleteSent(id)

    override suspend fun newestCreatedAt() = dao.newestCreatedAt()?.let(Instant::ofEpochMilli)

    override suspend fun hideThrough(through: Instant) = dao.hideThrough(through.toEpochMilli())

    override suspend fun requestClear(until: Instant) = dao.requestClear(until.toEpochMilli())

    override suspend fun clearUntil() = dao.clearUntil()?.let(Instant::ofEpochMilli)

    override suspend fun clearSent(until: Instant) = dao.clearSent(until.toEpochMilli())

    override fun observeOutbox() = dao.observeOutbox().map { rows -> rows.map { it.toModel() } }

    override suspend fun addToOutbox(entry: OutboxEntry) = dao.insertOutbox(entry.toEntity())

    override suspend fun unsent() = dao.unsent().map { it.toModel() }

    override suspend fun setOutboxState(key: String, state: OutboxState, error: String?) =
        dao.setOutboxState(key, state.name, error)

    override suspend fun setUploadId(key: String, uploadId: String?) = dao.setUploadId(key, uploadId)

    override suspend fun outboxFiles() = dao.outboxFiles().toSet()

    override suspend fun completeSend(key: String, push: InboxPush) = dao.completeSend(key, push.toEntity())

    override suspend fun removeFromOutbox(key: String) = dao.deleteOutbox(key)

    override suspend fun clear() = dao.clear()
}

internal fun OutboxEntry.toEntity() = OutboxEntity(
    key = key,
    type = push.type.name,
    title = push.title,
    body = push.body,
    url = push.url,
    targetDeviceId = (target as? SendTarget.Device)?.id,
    targetDeviceName = (target as? SendTarget.Device)?.name,
    state = state.name,
    error = error,
    createdAt = createdAt.toEpochMilli(),
    filePath = push.file?.path,
    fileName = push.file?.name,
    fileMediaType = push.file?.mediaType,
    fileSize = push.file?.size,
    fileSha256 = push.file?.sha256,
    uploadId = uploadId,
)

internal fun OutboxEntity.toModel(): OutboxEntry {
    val file = if (filePath != null && fileName != null && fileMediaType != null && fileSize != null && fileSha256 != null) {
        OutgoingFile(filePath, fileName, fileMediaType, fileSize, fileSha256)
    } else {
        null
    }
    // A file send missing its file can't go out; NOTE sends its text, which is the closest safe reading.
    val type = enumOr(type, PushType.NOTE).let { if (it == PushType.FILE && file == null) PushType.NOTE else it }
    return OutboxEntry(
        key = key,
        push = OutgoingPush(type, title, body, url, file),
        target = targetDeviceId?.let { SendTarget.Device(it, targetDeviceName.orEmpty()) } ?: SendTarget.AllDevices,
        // A state this version doesn't know is resent; the key makes that safe.
        state = enumOr(state, OutboxState.SENDING),
        error = error,
        createdAt = Instant.ofEpochMilli(createdAt),
        uploadId = uploadId,
    )
}

internal fun InboxPush.toEntity() = PushWithRecipients(
    push = PushEntity(
        id = id,
        type = type.name,
        title = title,
        body = body,
        url = url,
        createdAt = createdAt.toEpochMilli(),
        senderKind = sender.kind.name,
        senderDeviceId = sender.deviceId,
        senderDeviceName = sender.deviceName,
        fileId = file?.id,
        fileName = file?.name,
        fileMediaType = file?.mediaType,
        fileSize = file?.size,
        fileSha256 = file?.sha256,
        fileExpiresAt = file?.expiresAt?.toEpochMilli(),
        fileExpired = file?.expired,
    ),
    recipients = recipients.mapIndexed { index, r ->
        RecipientEntity(
            pushId = id,
            deviceId = r.deviceId,
            deviceName = r.deviceName,
            position = index,
            state = r.state.name,
            attempts = r.attempts,
            sentAt = r.sentAt?.toEpochMilli(),
            fetchedAt = r.fetchedAt?.toEpochMilli(),
            lastError = r.lastError,
        )
    },
    local = null,
)

internal fun PushWithRecipients.toModel(): InboxPush {
    val file = push.toFile()
    val type = enumOr(push.type, PushType.NOTE).let { if (it == PushType.FILE && file == null) PushType.NOTE else it }
    return InboxPush(
        id = push.id,
        type = type,
        title = push.title,
        body = push.body,
        url = push.url,
        createdAt = Instant.ofEpochMilli(push.createdAt),
        sender = Sender(enumOr(push.senderKind, Sender.Kind.WEB), push.senderDeviceId, push.senderDeviceName),
        recipients = recipients.sortedBy { it.position }.map { r ->
            Recipient(
                deviceId = r.deviceId,
                deviceName = r.deviceName,
                state = enumOr(r.state, DeliveryState.PENDING),
                attempts = r.attempts,
                sentAt = r.sentAt?.let(Instant::ofEpochMilli),
                fetchedAt = r.fetchedAt?.let(Instant::ofEpochMilli),
                lastError = r.lastError,
            )
        },
        file = file,
    )
}

private fun PushEntity.toFile(): PushFile? = PushFile(
    id = fileId ?: return null,
    name = fileName ?: return null,
    mediaType = fileMediaType ?: return null,
    size = fileSize ?: return null,
    sha256 = fileSha256 ?: return null,
    expiresAt = Instant.ofEpochMilli(fileExpiresAt ?: return null),
    expired = fileExpired ?: return null,
)

private fun PushWithRecipients.toStored() =
    StoredPush(toModel(), notified = local?.notified ?: false)

private inline fun <reified E : Enum<E>> enumOr(name: String, fallback: E): E =
    enumValues<E>().firstOrNull { it.name == name } ?: fallback
