package mby.selfpush.core.database

import androidx.room3.ColumnInfo
import androidx.room3.Embedded
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import androidx.room3.Relation

@Entity(tableName = "pushes", indices = [Index("created_at")])
data class PushEntity(
    @PrimaryKey val id: String,
    val type: String,
    val title: String,
    val body: String,
    val url: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "sender_kind") val senderKind: String,
    @ColumnInfo(name = "sender_device_id") val senderDeviceId: String?,
    @ColumnInfo(name = "sender_device_name") val senderDeviceName: String?,
    /** The file columns are all set for a file push and all null otherwise. */
    @ColumnInfo(name = "file_id") val fileId: String? = null,
    @ColumnInfo(name = "file_name") val fileName: String? = null,
    @ColumnInfo(name = "file_media_type") val fileMediaType: String? = null,
    @ColumnInfo(name = "file_size") val fileSize: Long? = null,
    @ColumnInfo(name = "file_sha256") val fileSha256: String? = null,
    @ColumnInfo(name = "file_expires_at") val fileExpiresAt: Long? = null,
    @ColumnInfo(name = "file_expired") val fileExpired: Boolean? = null,
)

/** A push's recipients are replaced as a whole whenever the push is stored. */
@Entity(
    tableName = "recipients",
    primaryKeys = ["push_id", "device_id"],
    foreignKeys = [
        ForeignKey(
            entity = PushEntity::class,
            parentColumns = ["id"],
            childColumns = ["push_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("device_id")],
)
data class RecipientEntity(
    @ColumnInfo(name = "push_id") val pushId: String,
    @ColumnInfo(name = "device_id") val deviceId: String,
    @ColumnInfo(name = "device_name") val deviceName: String,
    /** The server's order, so the list matches the website. */
    val position: Int,
    val state: String,
    val attempts: Int,
    @ColumnInfo(name = "sent_at") val sentAt: Long?,
    @ColumnInfo(name = "fetched_at") val fetchedAt: Long?,
    @ColumnInfo(name = "opened_at") val openedAt: Long?,
    @ColumnInfo(name = "last_error") val lastError: String?,
)

/**
 * What only this phone knows about a push. It lives apart from [PushEntity] so
 * storing the server's copy never resets it, and it has no foreign key so a
 * rebuild that deletes and re-inserts every push keeps it.
 */
@Entity(tableName = "push_local")
data class PushLocalEntity(
    @PrimaryKey @ColumnInfo(name = "push_id") val pushId: String,
    /** A notification was shown, or the push no longer needs one. */
    val notified: Boolean = false,
    /** Opened here, and the server has not confirmed it yet. */
    @ColumnInfo(name = "open_pending") val openPending: Boolean = false,
)

/** Where the event feed continues. There is at most one row. */
@Entity(tableName = "sync_state")
data class SyncStateEntity(
    @PrimaryKey val id: Int = 0,
    val cursor: Long,
)

/**
 * A send from this phone that the server has not confirmed. The row is
 * written before the share screen closes, and every attempt sends the same
 * request under [key], so a resend after a lost reply is recognised.
 */
@Entity(tableName = "outbox", indices = [Index("created_at")])
data class OutboxEntity(
    @PrimaryKey @ColumnInfo(name = "idempotency_key") val key: String,
    val type: String,
    val title: String,
    val body: String,
    val url: String?,
    /** Null sends to all devices. */
    @ColumnInfo(name = "target_device_id") val targetDeviceId: String?,
    @ColumnInfo(name = "target_device_name") val targetDeviceName: String?,
    val state: String,
    val error: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /** The file columns are all set for a file push and all null otherwise. */
    @ColumnInfo(name = "file_path") val filePath: String? = null,
    @ColumnInfo(name = "file_name") val fileName: String? = null,
    @ColumnInfo(name = "file_media_type") val fileMediaType: String? = null,
    @ColumnInfo(name = "file_size") val fileSize: Long? = null,
    @ColumnInfo(name = "file_sha256") val fileSha256: String? = null,
    @ColumnInfo(name = "upload_id") val uploadId: String? = null,
)

data class PushWithRecipients(
    @Embedded val push: PushEntity,
    @Relation(parentColumns = ["id"], entityColumns = ["push_id"])
    val recipients: List<RecipientEntity>,
    @Relation(parentColumns = ["id"], entityColumns = ["push_id"])
    val local: PushLocalEntity?,
)
