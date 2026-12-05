package mby.selfpush.core.data

import java.io.File
import java.time.Clock
import java.time.Duration
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mby.selfpush.core.database.InboxStore
import mby.selfpush.core.model.AccountDevice
import mby.selfpush.core.model.OutboxEntry
import mby.selfpush.core.model.OutboxState
import mby.selfpush.core.model.OutgoingFile
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.SelfpushApi

/**
 * Sending from this phone. A send is stored first and uploaded by
 * [OutboxEngine] whenever there is network, so leaving the share screen or
 * losing the connection never loses it.
 */
@Singleton
class OutboxRepository @Inject internal constructor(
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
    private val store: InboxStore,
    private val scheduler: InboxScheduler,
    private val files: OutboxFiles,
    private val clock: Clock,
) {
    val entries: Flow<List<OutboxEntry>> = store.observeOutbox()

    /** The devices this phone can send to, or null when they can't be loaded now. */
    suspend fun otherDevices(): List<AccountDevice>? =
        (sessions.authenticated { api.otherDevices(it) } as? ApiResult.Success)?.value

    /** Stores [color] for [deviceId] on the server, for all the account's devices. */
    suspend fun setDeviceColor(deviceId: String, color: String): Boolean =
        sessions.authenticated { api.setDeviceColor(it, deviceId, color) } is ApiResult.Success

    /** Queues [push] and returns once it is stored. Returns false when signed out. */
    suspend fun send(push: OutgoingPush, target: SendTarget): Boolean {
        if (sessions.state.first() !is SessionState.SignedIn) return false
        val entry = OutboxEntry(UUID.randomUUID().toString(), push, target, OutboxState.PENDING, null, clock.instant())
        store.addToOutbox(entry)
        scheduler.sendOutbox()
        return true
    }

    /** Tries a refused send again, under the same key, in case the cause has been fixed. */
    suspend fun retry(key: String) {
        store.setOutboxState(key, OutboxState.PENDING)
        scheduler.sendOutbox()
    }

    suspend fun discard(key: String) {
        val path = store.observeOutbox().first().find { it.key == key }?.push?.file?.path
        store.removeFromOutbox(key)
        path?.let(files::delete)
    }

    /** Sends what is waiting now rather than at the end of its retry backoff, for when the app is opened. */
    suspend fun resume() {
        if (store.unsent().isNotEmpty()) scheduler.sendOutbox()
    }
}

/**
 * Uploads queued sends, oldest first. Each attempt repeats the same request
 * under the same key. A file goes first: it is reserved, sent, and checked,
 * and the push then attaches it. Every step can be repeated, so an attempt
 * cut off anywhere picks up where it stopped.
 */
@Singleton
class OutboxEngine @Inject internal constructor(
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
    private val store: InboxStore,
    private val files: OutboxFiles,
    private val clock: Clock,
) {
    private val mutex = Mutex()

    suspend fun drain(): SyncOutcome = mutex.withLock {
        files.keepOnly(store.outboxFiles())
        val me = deviceId() ?: return@withLock SyncOutcome.DONE
        val outcome = sendAll()
        // A sign-out or a new enrollment during the upload clears the outbox; don't let a late reply refill it.
        if (deviceId() != me) store.clear()
        outcome
    }

    private suspend fun sendAll(): SyncOutcome {
        for (entry in store.unsent()) {
            // The server forgets keys after 7 days; resending later could make a second copy.
            if (Duration.between(entry.createdAt, clock.instant()) > KEY_LIFETIME) {
                store.setOutboxState(entry.key, OutboxState.FAILED, error = null)
                continue
            }
            // From here until the server answers, the push may or may not exist; only a resend can tell.
            store.setOutboxState(entry.key, OutboxState.SENDING)
            val step = send(entry)
            if (step is Step.Stop) return step.outcome
        }
        return SyncOutcome.DONE
    }

    private suspend fun send(entry: OutboxEntry): Step {
        val file = entry.push.file
        val uploadId = if (file == null) {
            null
        } else {
            when (val step = upload(entry, file)) {
                is Step.Ready -> step.uploadId
                else -> return step
            }
        }
        val result = sessions.authenticated { api.createPush(it, entry.key, entry.push, entry.target, uploadId) }
            ?: return Step.Stop(SyncOutcome.DONE)
        return when {
            result is ApiResult.Success -> {
                store.completeSend(entry.key, result.value)
                file?.let { files.delete(it.path) }
                Step.Next
            }
            // The upload expired or was used before the push could attach it; the file starts over.
            result is ApiResult.HttpError && result.code == "UPLOAD_NOT_READY" -> {
                store.setUploadId(entry.key, null)
                Step.Stop(SyncOutcome.RETRY)
            }
            else -> failed(entry, result)
        }
    }

    /** Gets [file] onto the server under the upload an earlier attempt reserved, or a new one. */
    private suspend fun upload(entry: OutboxEntry, file: OutgoingFile): Step {
        val content = File(file.path)
        if (!content.isFile || content.length() != file.size) return refuse(entry, FILE_MISSING)
        var uploadId = entry.uploadId
        // An upload that expired is reserved again once per attempt.
        repeat(2) {
            val id = uploadId ?: when (val reserved = sessions.authenticated { api.reserveUpload(it, file) }) {
                null -> return Step.Stop(SyncOutcome.DONE)
                is ApiResult.Success -> reserved.value.id.also { store.setUploadId(entry.key, it) }
                else -> return failed(entry, reserved)
            }
            val put = sessions.authenticated { api.putUploadContent(it, id, content) }
                ?: return Step.Stop(SyncOutcome.DONE)
            when {
                put is ApiResult.Success -> Unit
                // An earlier attempt got the content through, and perhaps further.
                put is ApiResult.HttpError && put.code == "UPLOAD_STATE" -> Unit
                put.uploadGone -> {
                    store.setUploadId(entry.key, null)
                    uploadId = null
                    return@repeat
                }
                else -> return failed(entry, put)
            }
            val done = sessions.authenticated { api.completeUpload(it, id, file.sha256) }
                ?: return Step.Stop(SyncOutcome.DONE)
            return when {
                done is ApiResult.Success -> Step.Ready(id)
                // Already attached by an earlier attempt whose reply was lost; the push resend finds it.
                done is ApiResult.HttpError && done.code == "UPLOAD_STATE" -> Step.Ready(id)
                // The server dropped what it got; send it again unless this copy itself is damaged.
                done is ApiResult.HttpError && done.code == "CHECKSUM_MISMATCH" ->
                    if (files.checksum(content) == file.sha256) Step.Stop(SyncOutcome.RETRY) else refuse(entry, FILE_DAMAGED)
                done.uploadGone -> {
                    store.setUploadId(entry.key, null)
                    uploadId = null
                    return@repeat
                }
                else -> failed(entry, done)
            }
        }
        return Step.Stop(SyncOutcome.RETRY)
    }

    private suspend fun failed(entry: OutboxEntry, result: ApiResult<*>): Step = when (result) {
        is ApiResult.Success -> Step.Next
        is ApiResult.HttpError -> when {
            result.credentialRejected -> Step.Stop(SyncOutcome.DONE)
            result.retryable || result.accountDisabled || result.code in RESEND -> Step.Stop(SyncOutcome.RETRY)
            else -> refuse(entry, result.message ?: result.code ?: "HTTP ${result.status}")
        }
        // Without a readable answer the push may exist; it stays in flight and is resent.
        is ApiResult.NetworkError, is ApiResult.InvalidResponse -> Step.Stop(SyncOutcome.RETRY)
    }

    private suspend fun refuse(entry: OutboxEntry, reason: String): Step {
        store.setOutboxState(entry.key, OutboxState.FAILED, reason)
        return Step.Next
    }

    private val ApiResult<*>.uploadGone: Boolean
        get() = this is ApiResult.HttpError && (code == "UPLOAD_EXPIRED" || (status == 404 && code == "NOT_FOUND"))

    private suspend fun deviceId(): String? =
        (sessions.state.first() as? SessionState.SignedIn)?.session?.deviceId

    private sealed interface Step {
        /** On to the next send: this one went out or was refused. */
        data object Next : Step

        data class Ready(val uploadId: String) : Step

        data class Stop(val outcome: SyncOutcome) : Step
    }

    private companion object {
        val KEY_LIFETIME: Duration = Duration.ofDays(6)

        /** A transfer that broke off, or one still running from an earlier attempt, is sent again later. */
        val RESEND = setOf("UPLOAD_IN_PROGRESS", "SIZE_MISMATCH", "UPLOAD_INCOMPLETE")

        const val FILE_MISSING = "The file is no longer on this phone. Share it again."
        const val FILE_DAMAGED = "The copy of the file on this phone is damaged. Share it again."
    }
}