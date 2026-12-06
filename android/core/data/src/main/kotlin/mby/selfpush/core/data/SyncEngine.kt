package mby.selfpush.core.data

import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mby.selfpush.core.database.InboxStore
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.DeviceCredential
import mby.selfpush.core.network.SelfpushApi

/** Shows the system notification for a push that arrived on this device. Implemented by the app. */
interface IncomingNotifier {
    fun notify(push: InboxPush)

    fun cancel(pushId: String)
}

interface ShareTargets {
    suspend fun refresh()
}

/**
 * Brings the phone's inbox up to date with the server. Every hint (a push
 * message, a live-stream signal, a pull to refresh) runs the same [sync], so
 * a lost or repeated hint costs nothing: the event cursor says what is new.
 */
@Singleton
class SyncEngine @Inject internal constructor(
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
    private val inbox: InboxStore,
    private val notifier: IncomingNotifier,
    private val shareTargets: ShareTargets,
    private val keys: KeyRegistration,
    private val trust: DeviceTrust,
    private val envelopes: EnvelopeReceiver,
    private val settings: SettingsReport,
    private val clock: Clock,
) {
    private val mutex = Mutex()

    suspend fun sync(): SyncOutcome = locked { me ->
        // First, so the events read next already remove what was deleted.
        sendDeletions()
        catchUp()
        for (push in inbox.toNotify(me)) {
            notifier.notify(push)
            inbox.markNotified(push.id)
        }
        // Reading a push is what tells the sender it arrived here.
        for (id in inbox.unfetched(me)) {
            val push = requestOrNull({ it.status == 404 }) { api.getPush(it, id) }
            if (push != null) inbox.upsert(push) else inbox.delete(id)
        }
        shareTargets.refresh()
        // Its own failures only delay the keys; they don't fail the inbox sync.
        keys.ensureRegistered()
        trust.refresh()
        // After the refresh, so envelopes from a device accepted just now open.
        envelopes.receive()
        // A report that failed earlier goes again now.
        settings.report()
        SyncOutcome.DONE
    }

    private suspend fun catchUp() {
        var cursor = inbox.cursor() ?: rebuild()
        var rebuilt = false
        var pages = 0
        while (true) {
            val page = requestOrNull({ it.status == 410 && !rebuilt }) { api.events(it, cursor) }
            if (page == null) {
                // The server no longer has every event since our cursor; start from a fresh list.
                rebuilt = true
                cursor = rebuild()
                continue
            }
            if (!inbox.applyEvents(cursor, page.pushes, page.deleted, page.cursor)) return
            cursor = page.cursor
            if (!page.hasMore) return
            if (++pages >= MAX_EVENT_PAGES) throw Stop(SyncOutcome.RETRY)
        }
    }

    /**
     * Asks the server to delete what was removed everywhere from this phone,
     * once the time to undo has passed. The deletions come back as events,
     * which remove the pushes here.
     */
    private suspend fun sendDeletions() {
        // A refusal that retrying cannot fix gives up that delete, so it never blocks syncing;
        // the push stays removed from this phone.
        val refused = { e: ApiResult.HttpError -> !e.retryable && !e.credentialRejected && !e.accountDisabled }
        for (id in inbox.dueDeletes(clock.instant())) {
            requestOrNull(refused) { api.deletePush(it, id) }
            inbox.deleteSent(id)
        }
        inbox.clearUntil()?.let { until ->
            requestOrNull(refused) { api.clearPushes(it, until) }
            inbox.clearSent(until)
        }
    }

    /** Loads the newest pushes and returns the event cursor they are current to. */
    private suspend fun rebuild(): Long {
        val first = request { api.listPushes(it) }
        val pushes = first.pushes.toMutableList()
        var page = first
        var pages = 1
        while (page.hasMore && pages < MAX_LIST_PAGES && pushes.isNotEmpty()) {
            val before = pushes.last().id
            page = request { api.listPushes(it, before = before) }
            pushes += page.pushes
            pages++
        }
        // Events after the first page's cursor are replayed next, so nothing between the pages is lost.
        inbox.replaceAll(pushes, first.cursor)
        return first.cursor
    }

    private suspend fun locked(block: suspend (myDeviceId: String) -> SyncOutcome): SyncOutcome = mutex.withLock {
        val me = deviceId() ?: return SyncOutcome.DONE
        val outcome = try {
            block(me)
        } catch (stop: Stop) {
            stop.outcome
        }
        // A sign-out or a new enrollment during the sync clears the inbox; don't leave the old data behind.
        if (deviceId() != me) inbox.clear()
        outcome
    }

    private suspend fun deviceId(): String? =
        (sessions.state.first() as? SessionState.SignedIn)?.session?.deviceId

    private suspend fun <T> request(call: suspend (DeviceCredential) -> ApiResult<T>): T =
        requestOrNull({ false }, call) ?: throw Stop(SyncOutcome.FAILED)

    /** Returns the value, or null for an HTTP error that [expected] accepts. Any other failure ends the sync. */
    private suspend fun <T> requestOrNull(
        expected: (ApiResult.HttpError) -> Boolean,
        call: suspend (DeviceCredential) -> ApiResult<T>,
    ): T? = when (val result = sessions.authenticated(call) ?: throw Stop(SyncOutcome.DONE)) {
        is ApiResult.Success -> result.value
        is ApiResult.HttpError -> when {
            expected(result) -> null
            result.credentialRejected -> throw Stop(SyncOutcome.DONE)
            result.retryable || result.accountDisabled -> throw Stop(SyncOutcome.RETRY)
            else -> throw Stop(SyncOutcome.FAILED)
        }
        is ApiResult.NetworkError -> throw Stop(SyncOutcome.RETRY)
        is ApiResult.InvalidResponse -> throw Stop(SyncOutcome.FAILED)
    }

    private class Stop(val outcome: SyncOutcome) : Exception(null, null, false, false)

    private companion object {
        const val MAX_EVENT_PAGES = 50
        // 1000 pushes; older ones stay on the website.
        const val MAX_LIST_PAGES = 10
    }
}
