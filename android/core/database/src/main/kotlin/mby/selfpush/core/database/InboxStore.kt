package mby.selfpush.core.database

import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import mby.selfpush.core.model.DeliveryState
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.Recipient
import mby.selfpush.core.model.Sender

/** A push plus what only this phone knows about it. */
data class StoredPush(val push: InboxPush, val notified: Boolean, val openPending: Boolean)

/** The phone's copy of the inbox and the event cursor it is current to. */
interface InboxStore {
    /** Newest first. */
    fun observeAll(): Flow<List<StoredPush>>

    fun observe(id: String): Flow<StoredPush?>

    /** Null until the first full load. */
    suspend fun cursor(): Long?

    /** Applies an event page if [expectedCursor] is still current; see [InboxDao.applyEvents]. */
    suspend fun applyEvents(expectedCursor: Long, pushes: List<InboxPush>, nextCursor: Long): Boolean

    suspend fun replaceAll(pushes: List<InboxPush>, cursor: Long)

    suspend fun upsert(push: InboxPush)

    suspend fun delete(id: String)

    suspend fun toNotify(deviceId: String): List<InboxPush>

    suspend fun markNotified(id: String)

    suspend fun unfetched(deviceId: String): List<String>

    suspend fun setOpenPending(id: String, pending: Boolean)

    suspend fun pendingOpens(): List<String>

    suspend fun clear()
}

@Singleton
class RoomInboxStore @Inject constructor(private val dao: InboxDao) : InboxStore {
    override fun observeAll() = dao.observeAll().map { rows -> rows.map { it.toStored() } }

    override fun observe(id: String) = dao.observe(id).map { it?.toStored() }

    override suspend fun cursor() = dao.cursor()

    override suspend fun applyEvents(expectedCursor: Long, pushes: List<InboxPush>, nextCursor: Long) =
        dao.applyEvents(expectedCursor, pushes.map { it.toEntity() }, nextCursor)

    override suspend fun replaceAll(pushes: List<InboxPush>, cursor: Long) =
        dao.replaceAll(pushes.map { it.toEntity() }, cursor)

    override suspend fun upsert(push: InboxPush) = dao.upsert(push.toEntity())

    override suspend fun delete(id: String) = dao.delete(id)

    override suspend fun toNotify(deviceId: String) = dao.toNotify(deviceId).map { it.toModel() }

    override suspend fun markNotified(id: String) = dao.markNotified(id)

    override suspend fun unfetched(deviceId: String) = dao.unfetched(deviceId)

    override suspend fun setOpenPending(id: String, pending: Boolean) = dao.setOpenPending(id, pending)

    override suspend fun pendingOpens() = dao.pendingOpens()

    override suspend fun clear() = dao.clear()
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
            openedAt = r.openedAt?.toEpochMilli(),
            lastError = r.lastError,
        )
    },
    local = null,
)

internal fun PushWithRecipients.toModel() = InboxPush(
    id = push.id,
    type = enumOr(push.type, PushType.NOTE),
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
            openedAt = r.openedAt?.let(Instant::ofEpochMilli),
            lastError = r.lastError,
        )
    },
)

private fun PushWithRecipients.toStored() =
    StoredPush(toModel(), notified = local?.notified ?: false, openPending = local?.openPending ?: false)

private inline fun <reified E : Enum<E>> enumOr(name: String, fallback: E): E =
    enumValues<E>().firstOrNull { it.name == name } ?: fallback
