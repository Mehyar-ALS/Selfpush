package mby.selfpush.core.data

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
    private val clock: Clock,
) {
    val entries: Flow<List<OutboxEntry>> = store.observeOutbox()

    /** The devices this phone can send to, or null when they can't be loaded now. */
    suspend fun otherDevices(): List<AccountDevice>? =
        (sessions.authenticated { api.otherDevices(it) } as? ApiResult.Success)?.value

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

    suspend fun discard(key: String) = store.removeFromOutbox(key)

    /** Sends what is waiting now rather than at the end of its retry backoff, for when the app is opened. */
    suspend fun resume() {
        if (store.unsent().isNotEmpty()) scheduler.sendOutbox()
    }
}

/** Uploads queued sends, oldest first. Each attempt repeats the same request under the same key. */
@Singleton
class OutboxEngine @Inject internal constructor(
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
    private val store: InboxStore,
    private val clock: Clock,
) {
    private val mutex = Mutex()

    suspend fun drain(): SyncOutcome = mutex.withLock {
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
            val result = sessions.authenticated { api.createPush(it, entry.key, entry.push, entry.target) }
                ?: return SyncOutcome.DONE
            when (result) {
                is ApiResult.Success -> store.completeSend(entry.key, result.value)
                is ApiResult.HttpError -> when {
                    result.credentialRejected -> return SyncOutcome.DONE
                    result.retryable || result.accountDisabled -> return SyncOutcome.RETRY
                    else -> store.setOutboxState(
                        entry.key,
                        OutboxState.FAILED,
                        result.message ?: result.code ?: "HTTP ${result.status}",
                    )
                }
                // Without a readable answer the push may exist; it stays in flight and is resent.
                is ApiResult.NetworkError, is ApiResult.InvalidResponse -> return SyncOutcome.RETRY
            }
        }
        return SyncOutcome.DONE
    }

    private suspend fun deviceId(): String? =
        (sessions.state.first() as? SessionState.SignedIn)?.session?.deviceId

    private companion object {
        val KEY_LIFETIME: Duration = Duration.ofDays(6)
    }
}
