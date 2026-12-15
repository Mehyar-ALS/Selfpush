package mby.selfpush.core.data

import java.time.Clock
import java.time.Duration
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mby.selfpush.core.database.InboxStore
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.SelfpushApi

/** The inbox as the screens see it: the local copy, kept current by [SyncEngine]. */
@Singleton
class InboxRepository @Inject internal constructor(
    sessions: SessionRepository,
    private val store: InboxStore,
    private val engine: SyncEngine,
    private val notifier: IncomingNotifier,
    private val scheduler: InboxScheduler,
    private val clock: Clock,
) {
    private val viewer: Flow<Viewer?> = sessions.state.mapViewer()

    val items: Flow<List<InboxItem>> = combine(viewer, store.observeAll()) { me, rows ->
        if (me == null) emptyList() else rows.map { me.item(it.push) }
    }

    fun item(id: String): Flow<InboxItem?> = combine(viewer, store.observe(id)) { me, row ->
        if (me == null || row == null) null else me.item(row.push)
    }

    suspend fun refresh(): SyncOutcome = engine.sync()

    /** The user has seen [id] here, so its notification goes away and is not posted later. */
    suspend fun markSeen(id: String) {
        notifier.cancel(id)
        store.markNotified(id)
    }

    /** Removes [id] from this phone only; other devices and the website keep it. */
    suspend fun removeHere(id: String) {
        notifier.cancel(id)
        store.hide(id)
    }

    /**
     * Removes [id] here at once and deletes it for every device and the server
     * after [UNDO_TIME], unless [undo] is called first. The request survives
     * the app closing.
     */
    suspend fun deleteEverywhere(id: String) {
        notifier.cancel(id)
        store.hide(id, deleteAfter = clock.instant().plus(UNDO_TIME))
        scheduler.syncAfter(UNDO_TIME)
    }

    /** Puts back a push removed with [removeHere], or with [deleteEverywhere] while it can still be undone. */
    suspend fun undo(id: String) = store.unhide(id)

    /** Removes every push in the inbox now from this phone only. */
    suspend fun clearHere() {
        store.newestCreatedAt()?.let { store.hideThrough(it) }
    }

    /** Removes every push in the inbox now from this phone, and deletes them for every device and the server. */
    suspend fun clearEverywhere() {
        val newest = store.newestCreatedAt() ?: return
        store.hideThrough(newest)
        store.requestClear(newest)
        scheduler.sync()
    }

    companion object {
        /** How long a delete for every device can be undone; a little longer than a long snackbar. */
        val UNDO_TIME: Duration = Duration.ofSeconds(12)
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

/** This device, and whether titles are shown: pushes kept from before titles were turned off keep theirs here. */
private data class Viewer(val deviceId: String, val titles: Boolean) {
    fun item(push: InboxPush): InboxItem = InboxItem.of(if (titles) push else push.copy(title = ""), deviceId)
}

private fun Flow<SessionState>.mapViewer(): Flow<Viewer?> =
    map { state -> (state as? SessionState.SignedIn)?.session?.let { Viewer(it.deviceId, it.pushTitles) } }
        .distinctUntilChanged()
