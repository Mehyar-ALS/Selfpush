package mby.selfpush.core.database

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
abstract class InboxDao {

    /** The inbox as shown: without pushes removed from this phone. */
    @Transaction
    @Query(
        """
        SELECT p.* FROM pushes p LEFT JOIN push_local l ON l.push_id = p.id
        WHERE coalesce(l.hidden, 0) = 0
            AND p.created_at > coalesce((SELECT hidden_through FROM sync_state WHERE id = 0), -1)
        ORDER BY p.created_at DESC, p.id DESC
        """,
    )
    abstract fun observeAll(): Flow<List<PushWithRecipients>>

    @Transaction
    @Query("SELECT * FROM pushes WHERE id = :id")
    abstract fun observe(id: String): Flow<PushWithRecipients?>

    @Query("SELECT cursor FROM sync_state WHERE id = 0")
    abstract suspend fun cursor(): Long?

    /** Pushes sent to [deviceId] that it has not fetched and has not announced yet. */
    @Transaction
    @Query(
        """
        SELECT p.* FROM pushes p
        JOIN recipients r ON r.push_id = p.id AND r.device_id = :deviceId
        JOIN push_local l ON l.push_id = p.id
        WHERE r.fetched_at IS NULL AND l.notified = 0 AND l.hidden = 0
        ORDER BY p.created_at, p.id
        """,
    )
    abstract suspend fun toNotify(deviceId: String): List<PushWithRecipients>

    @Query("SELECT push_id FROM recipients WHERE device_id = :deviceId AND fetched_at IS NULL")
    abstract suspend fun unfetched(deviceId: String): List<String>

    @Query("UPDATE push_local SET notified = 1 WHERE push_id = :id")
    abstract suspend fun markNotified(id: String)

    @Transaction
    open suspend fun delete(id: String) {
        deletePush(id)
        deleteLocal(id)
    }

    @Query("DELETE FROM pushes WHERE id = :id")
    protected abstract suspend fun deletePush(id: String)

    @Query("DELETE FROM push_local WHERE push_id = :id")
    protected abstract suspend fun deleteLocal(id: String)

    /**
     * Applies one page of the event feed if it continues from the stored
     * cursor. Returns false, changing nothing, for a page that a concurrent or
     * older request already applied.
     */
    @Transaction
    open suspend fun applyEvents(
        expectedCursor: Long,
        pushes: List<PushWithRecipients>,
        deleted: List<String>,
        nextCursor: Long,
    ): Boolean {
        if (cursor() != expectedCursor) return false
        pushes.forEach { store(it) }
        // After the stores: a page can hold a push's creation and its deletion.
        deleted.forEach { delete(it) }
        setCursor(nextCursor)
        return true
    }

    /** Replaces every push with a fresh list, keeping what only this phone knows about them. */
    @Transaction
    open suspend fun replaceAll(pushes: List<PushWithRecipients>, cursor: Long) {
        deleteAllPushes()
        pushes.forEach { store(it) }
        deleteOrphanedLocal()
        setCursor(cursor)
    }

    /** Stores the server's current copy of one push without moving the cursor. */
    @Transaction
    open suspend fun upsert(push: PushWithRecipients) = store(push)

    @Transaction
    open suspend fun clear() {
        deleteAllPushes()
        deleteAllLocal()
        deleteSyncState()
        deleteAllOutbox()
    }

    @Query("SELECT * FROM outbox ORDER BY created_at DESC, idempotency_key")
    abstract fun observeOutbox(): Flow<List<OutboxEntity>>

    @Query("SELECT * FROM outbox WHERE state IN ('PENDING', 'SENDING') ORDER BY created_at, idempotency_key")
    abstract suspend fun unsent(): List<OutboxEntity>

    @Insert
    abstract suspend fun insertOutbox(entry: OutboxEntity)

    @Query("UPDATE outbox SET state = :state, error = :error WHERE idempotency_key = :key")
    abstract suspend fun setOutboxState(key: String, state: String, error: String?)

    @Query("UPDATE outbox SET upload_id = :uploadId WHERE idempotency_key = :key")
    abstract suspend fun setUploadId(key: String, uploadId: String?)

    @Query("SELECT file_path FROM outbox WHERE file_path IS NOT NULL")
    abstract suspend fun outboxFiles(): List<String>

    @Query("DELETE FROM outbox WHERE idempotency_key = :key")
    abstract suspend fun deleteOutbox(key: String)

    /** The server has the push: show it in the inbox and drop the send in one step, so it never shows twice. */
    @Transaction
    open suspend fun completeSend(key: String, push: PushWithRecipients) {
        store(push)
        deleteOutbox(key)
    }

    @Query("DELETE FROM outbox")
    protected abstract suspend fun deleteAllOutbox()

    private suspend fun store(push: PushWithRecipients) {
        upsertPush(push.push)
        deleteRecipients(push.push.id)
        insertRecipients(push.recipients)
        insertLocal(PushLocalEntity(push.push.id))
    }

    @Upsert
    protected abstract suspend fun upsertPush(push: PushEntity)

    @Query("DELETE FROM recipients WHERE push_id = :pushId")
    protected abstract suspend fun deleteRecipients(pushId: String)

    @Insert
    protected abstract suspend fun insertRecipients(recipients: List<RecipientEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertLocal(local: PushLocalEntity)

    /** Moves the cursor and keeps the rest of the row, such as what was cleared. */
    @Query("INSERT INTO sync_state (id, cursor) VALUES (0, :cursor) ON CONFLICT (id) DO UPDATE SET cursor = excluded.cursor")
    protected abstract suspend fun setCursor(cursor: Long)

    /** Removes [id] from this phone's inbox; with [deleteAfter], also asks the server to delete it then. */
    @Query("UPDATE push_local SET hidden = 1, notified = 1, delete_after = :deleteAfter WHERE push_id = :id")
    abstract suspend fun hide(id: String, deleteAfter: Long?)

    /** Undoes [hide], as long as the server was not asked yet. */
    @Query("UPDATE push_local SET hidden = 0, delete_after = NULL WHERE push_id = :id")
    abstract suspend fun unhide(id: String)

    @Query("SELECT push_id FROM push_local WHERE delete_after <= :now")
    abstract suspend fun dueDeletes(now: Long): List<String>

    /** The server has the delete: the event feed removes the push. */
    @Query("UPDATE push_local SET delete_after = NULL WHERE push_id = :id")
    abstract suspend fun deleteSent(id: String)

    @Query("SELECT max(created_at) FROM pushes")
    abstract suspend fun newestCreatedAt(): Long?

    @Query("UPDATE sync_state SET hidden_through = max(coalesce(hidden_through, :through), :through) WHERE id = 0")
    abstract suspend fun hideThrough(through: Long)

    @Query("UPDATE sync_state SET clear_until = max(coalesce(clear_until, :until), :until) WHERE id = 0")
    abstract suspend fun requestClear(until: Long)

    @Query("SELECT clear_until FROM sync_state WHERE id = 0")
    abstract suspend fun clearUntil(): Long?

    /** The server cleared through [until]; a newer request made meanwhile stays. */
    @Query("UPDATE sync_state SET clear_until = NULL WHERE id = 0 AND clear_until = :until")
    abstract suspend fun clearSent(until: Long)

    @Query("DELETE FROM pushes")
    protected abstract suspend fun deleteAllPushes()

    @Query("DELETE FROM push_local WHERE push_id NOT IN (SELECT id FROM pushes)")
    protected abstract suspend fun deleteOrphanedLocal()

    @Query("DELETE FROM push_local")
    protected abstract suspend fun deleteAllLocal()

    @Query("DELETE FROM sync_state")
    protected abstract suspend fun deleteSyncState()
}
