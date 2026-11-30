package mby.selfpush.core.data

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mby.selfpush.core.database.InboxStore
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.SelfpushApi

/** The inbox as the screens see it: the local copy, kept current by [SyncEngine]. */
@Singleton
class InboxRepository @Inject internal constructor(
    sessions: SessionRepository,
    private val store: InboxStore,
    private val engine: SyncEngine,
    private val scheduler: InboxScheduler,
    private val notifier: IncomingNotifier,
) {
    private val deviceId: Flow<String?> = sessions.state.mapDeviceId()

    val items: Flow<List<InboxItem>> = combine(deviceId, store.observeAll()) { me, rows ->
        if (me == null) emptyList() else rows.map { InboxItem.of(it.push, me, it.openPending) }
    }

    fun item(id: String): Flow<InboxItem?> = combine(deviceId, store.observe(id)) { me, row ->
        if (me == null || row == null) null else InboxItem.of(row.push, me, row.openPending)
    }

    suspend fun refresh(): SyncOutcome = engine.sync()

    /** Records that the user opened [id] here; the server hears about it as soon as there is network. */
    suspend fun markOpened(id: String) {
        notifier.cancel(id)
        val item = item(id).first() ?: return
        if (!item.unread) return
        store.setOpenPending(id, true)
        scheduler.reportOpens()
    }
}

/**
 * Keeps the live stream open while the app is visible, so pushes show up
 * without waiting for a push message. Returns once the app is signed out.
 */
class LiveUpdates @Inject internal constructor(
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
    private val engine: SyncEngine,
) {
    suspend fun run() = coroutineScope {
        val signals = Channel<Unit>(Channel.CONFLATED)
        // The stream says only that something changed; one sync catches up however many signals came in.
        val syncer = launch { for (signal in signals) engine.sync() }
        var wait = MIN_WAIT_MS
        while (true) {
            val result = sessions.authenticated { api.live(it) { signals.trySend(Unit) } } ?: break
            when (result) {
                is ApiResult.Success -> wait = MIN_WAIT_MS
                is ApiResult.HttpError -> if (result.credentialRejected) break
                else -> Unit
            }
            delay(wait)
            wait = (wait * 2).coerceAtMost(MAX_WAIT_MS)
        }
        syncer.cancel()
    }

    private companion object {
        // The server asks for 5 s between reconnects.
        const val MIN_WAIT_MS = 5_000L
        const val MAX_WAIT_MS = 60_000L
    }
}

private fun Flow<SessionState>.mapDeviceId(): Flow<String?> =
    map { (it as? SessionState.SignedIn)?.session?.deviceId }.distinctUntilChanged()
