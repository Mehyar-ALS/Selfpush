package mby.selfpush.core.data

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/*
 * Notification mirroring (T8). The sending phone's listener turns each
 * notification it may mirror into a [MirrorItem] and queues it here; a worker
 * seals the queued changes as one batch to every paired device. Receivers
 * apply batches in sequence order and show each item as a system
 * notification while it is active on the sender. Nothing is kept after it is
 * removed there, and the server's copy expires after a day.
 *
 * Actions (T9): a copy can carry Dismiss and the source's own background
 * buttons. Tapping one sends an [ActionCommand] to the sending phone alone,
 * which checks it, records it, runs it at most once and answers with an
 * [ActionResult] that the copy shows.
 */

/** The envelope payload type for mirrored notifications. */
internal const val MIRROR_TYPE = "notifications"

/** How long the server holds a batch for a device that is offline. */
internal const val MIRROR_LIFETIME_SECONDS = 24L * 60 * 60

/** The mirroring choices on this device. */
data class MirrorSettings(
    /** Send this phone's notifications; off is the pause, keeping the chosen apps. */
    val sendEnabled: Boolean = false,
    val allowedPackages: Set<String> = emptySet(),
    val skipSilent: Boolean = true,
    /** Show notifications that other phones mirror to this one. */
    val showFromOthers: Boolean = false,
    /** Package name to when it last notified, for ordering the app list. */
    val recentPackages: Map<String, Long> = emptyMap(),
    /** Let paired phones dismiss this phone's notifications and use their buttons. */
    val allowActions: Boolean = true,
    /** This phone shares its SMS (T12). */
    val smsShared: Boolean = false,
)

/** A button of the source notification that a copy offers; [index] is its place there. */
@Serializable
data class MirrorAction(val index: Int, val title: String, val input: Boolean = false)

/** One mirrored notification, as it travels between devices. */
@Serializable
data class MirrorItem(
    /** A hash of the sender's notification key: stable, but says nothing about the notification. */
    val id: String,
    val pkg: String,
    val app: String,
    val title: String? = null,
    val text: String? = null,
    val postedAt: Long,
    /** The app marked it private: hide its content on the lock screen. */
    val private: Boolean = false,
    /** Buttons the copy offers; empty when the sending phone doesn't allow actions. */
    val actions: List<MirrorAction> = emptyList(),
    /** The copy offers Dismiss, which clears the notification on the sending phone. */
    val dismiss: Boolean = false,
)

/** What the listener knows about a notification, before deciding whether to mirror it. */
class NotificationFacts(
    val key: String,
    val packageName: String,
    val appName: String,
    val title: String?,
    val text: String?,
    val postedAtMillis: Long,
    val ongoing: Boolean,
    val groupSummary: Boolean,
    val silent: Boolean,
    /** Notification.VISIBILITY_*: 1 public, 0 private, -1 secret. */
    val visibility: Int,
    /** Selfpush's own test notification, which travels the mirroring path on purpose. */
    val isTest: Boolean,
    /** Buttons that run without opening a screen, so another phone can use them. */
    val actions: List<MirrorAction> = emptyList(),
    val clearable: Boolean = true,
    /**
     * Android marked it as holding a one-time code and gives listeners a copy
     * with its text blanked (Android 15+). Texts still arrive through SMS sharing.
     */
    val sensitive: Boolean = false,
)

/** One batch of changes from a sender; [seq] orders batches from the same sender. */
@Serializable
internal data class MirrorBatch(
    val v: Int = 1,
    val seq: Long,
    /** A snapshot lists every mirrored notification; anything older and missing is gone. */
    val snapshot: Boolean = false,
    val upserts: List<MirrorItem> = emptyList(),
    val removes: List<String> = emptyList(),
)

/** What a receiver does with a batch. */
sealed interface MirrorChange {
    data class Show(val item: MirrorItem) : MirrorChange

    data class Hide(val id: String) : MirrorChange
}

/** Shows and removes mirrored notifications on this device. Implemented by the app. */
interface MirrorDisplay {
    fun show(sourceId: String, sourceName: String, item: MirrorItem)

    fun hide(sourceId: String, id: String)

    fun hideAll()

    /** Shows how a command on copy [id] went: null while it is being sent. */
    fun status(sourceId: String, sourceName: String, id: String, outcome: ActionOutcome?)
}

internal object Mirror {
    const val MAX_TITLE = 200
    const val MAX_TEXT = 2000
    private const val SNAPSHOT_TEXT = 300

    /** Room for the envelope's own fields under [mby.selfpush.core.crypto.Envelopes.MAX_BODY_SIZE]. */
    const val MAX_BATCH_BYTES = 15 * 1024

    /** How long a receiver remembers an item after it last changed, to order late batches. */
    const val REMEMBER_SECONDS = MIRROR_LIFETIME_SECONDS + 2 * 60 * 60

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    fun id(key: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray()).copyOf(16))

    /** Whether [facts] may be mirrored under [settings]; [ownPackage] is Selfpush's. */
    fun accepts(settings: MirrorSettings, facts: NotificationFacts, ownPackage: String): Boolean {
        if (!settings.sendEnabled) return false
        val chosen = if (facts.packageName == ownPackage) facts.isTest else facts.packageName in settings.allowedPackages
        return chosen &&
            !facts.ongoing &&
            !facts.groupSummary &&
            !(settings.skipSilent && facts.silent && !facts.isTest) &&
            facts.visibility != -1 &&
            !facts.sensitive &&
            !(facts.title.isNullOrBlank() && facts.text.isNullOrBlank())
    }

    /** Android shows at most three buttons; Dismiss takes one. */
    const val MAX_BUTTONS = 3
    const val MAX_ACTION_TITLE = 40

    fun item(facts: NotificationFacts, allowActions: Boolean = false) = MirrorItem(
        id = id(facts.key),
        pkg = facts.packageName,
        app = facts.appName.take(MAX_TITLE),
        title = facts.title?.take(MAX_TITLE),
        text = facts.text?.take(MAX_TEXT),
        postedAt = facts.postedAtMillis,
        private = facts.visibility == 0,
        actions = if (allowActions) {
            facts.actions.take(if (facts.clearable) MAX_BUTTONS - 1 else MAX_BUTTONS)
                .map { it.copy(title = it.title.take(MAX_ACTION_TITLE)) }
        } else {
            emptyList()
        },
        dismiss = allowActions && facts.clearable,
    )

    fun encode(batch: MirrorBatch): ByteArray = json.encodeToString(MirrorBatch.serializer(), batch).encodeToByteArray()

    fun decode(body: ByteArray): MirrorBatch? = try {
        json.decodeFromString(MirrorBatch.serializer(), body.decodeToString()).takeIf { it.v == 1 }
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /**
     * Splits queued changes into batches that each fit an envelope, numbered
     * from [firstSeq]. A snapshot must travel whole, so its texts are
     * shortened and then its oldest items dropped until it fits.
     */
    fun batches(pending: MirrorPending, firstSeq: Long): List<MirrorBatch> {
        if (pending.snapshot) {
            var items = pending.upserts.values.sortedByDescending { it.postedAt }
            var batch = MirrorBatch(seq = firstSeq, snapshot = true, upserts = items)
            if (encode(batch).size > MAX_BATCH_BYTES) {
                items = items.map { it.copy(text = it.text?.take(SNAPSHOT_TEXT)) }
                batch = batch.copy(upserts = items)
            }
            while (encode(batch).size > MAX_BATCH_BYTES && items.isNotEmpty()) {
                items = items.dropLast(1)
                batch = batch.copy(upserts = items)
            }
            return listOf(batch)
        }
        val out = mutableListOf<MirrorBatch>()
        var current = MirrorBatch(seq = firstSeq, removes = pending.removes.toList())
        for (item in pending.upserts.values.sortedBy { it.postedAt }) {
            val next = current.copy(upserts = current.upserts + item)
            if (encode(next).size <= MAX_BATCH_BYTES || current.upserts.isEmpty() && current.removes.isEmpty()) {
                current = next
            } else {
                out += current
                current = MirrorBatch(seq = current.seq + 1, upserts = listOf(item))
            }
        }
        if (current.upserts.isNotEmpty() || current.removes.isNotEmpty()) out += current
        return out
    }

    /**
     * Applies [batch] to what this receiver knows about one sender. A change
     * applies only when it is newer than the last change to that item, so
     * batches that arrive late or twice change nothing.
     */
    fun apply(known: Map<String, KnownItem>, batch: MirrorBatch, nowSeconds: Long): Pair<Map<String, KnownItem>, List<MirrorChange>> {
        val next = known.filterValues { it.atSeconds >= nowSeconds - REMEMBER_SECONDS }.toMutableMap()
        val changes = mutableListOf<MirrorChange>()
        fun newer(id: String) = (next[id]?.seq ?: Long.MIN_VALUE) < batch.seq
        if (batch.snapshot) {
            val listed = batch.upserts.mapTo(HashSet()) { it.id }
            for ((id, entry) in next.toMap()) {
                if (entry.live && id !in listed && entry.seq < batch.seq) {
                    next[id] = KnownItem(batch.seq, live = false, atSeconds = nowSeconds)
                    changes += MirrorChange.Hide(id)
                }
            }
        }
        for (id in batch.removes) {
            if (newer(id)) {
                if (next[id]?.live == true) changes += MirrorChange.Hide(id)
                next[id] = KnownItem(batch.seq, live = false, atSeconds = nowSeconds)
            }
        }
        for (item in batch.upserts) {
            if (newer(item.id)) {
                next[item.id] = KnownItem(batch.seq, live = true, atSeconds = nowSeconds)
                changes += MirrorChange.Show(item)
            }
        }
        return next to changes
    }
}

/** Changes waiting to be sent; [version] grows with every change. */
@Serializable
internal data class MirrorPending(
    val snapshot: Boolean = false,
    val upserts: Map<String, MirrorItem> = emptyMap(),
    val removes: Set<String> = emptySet(),
    val version: Long = 0,
) {
    val isEmpty get() = !snapshot && upserts.isEmpty() && removes.isEmpty()
}

/** What a receiver remembers about one item: only its order and whether it is shown. */
@Serializable
internal data class KnownItem(val seq: Long, val live: Boolean, val atSeconds: Long)

/** Mirroring state in [LocalState]; cleared with the session. */
@Serializable
internal data class StoredMirror(
    val sendEnabled: Boolean = false,
    val allowedPackages: Set<String> = emptySet(),
    val skipSilent: Boolean = true,
    val showFromOthers: Boolean = false,
    val recentPackages: Map<String, Long> = emptyMap(),
    val allowActions: Boolean = true,
    val pending: MirrorPending = MirrorPending(),
    /** Items the receivers were last told are active. */
    val mirroredIds: Set<String> = emptySet(),
    val lastSeq: Long = 0,
    /** Per sending device, what this device knows about its items. */
    val received: Map<String, Map<String, KnownItem>> = emptyMap(),
    /** Commands and results waiting to be sent, each to one device. */
    val outgoing: List<Outgoing> = emptyList(),
    /** Commands this phone took on, by command id, so none runs twice. */
    val handled: Map<String, HandledCommand> = emptyMap(),
)

/** Asks for queued mirror changes to be sent soon. */
fun interface MirrorScheduler {
    fun send()
}

@Singleton
class MirrorRepository @Inject internal constructor(
    private val store: DataStore<LocalState>,
    private val pairing: PairingRepository,
    private val sender: EnvelopeSender,
    private val scheduler: MirrorScheduler,
    private val display: MirrorDisplay,
    private val executor: ActionExecutor,
    private val clock: Clock,
) {
    private val sendLock = Mutex()

    val settings: Flow<MirrorSettings> = store.data.map { state ->
        val m = state.mirror
        MirrorSettings(m.sendEnabled, m.allowedPackages, m.skipSilent, m.showFromOthers, m.recentPackages, m.allowActions, state.sms.shareEnabled)
    }.distinctUntilChanged()

    /** How many devices this one would mirror to. */
    val pairedCount: Flow<Int> = store.data.map { it.pairedDevices.size }.distinctUntilChanged()

    /** The listener saw [facts] posted or changed: mirror it, or remove it if it no longer qualifies. */
    suspend fun observed(facts: NotificationFacts, ownPackage: String) {
        if (facts.packageName != ownPackage) noticed(facts.packageName)
        val current = settings.first()
        if (Mirror.accepts(current, facts, ownPackage)) posted(Mirror.item(facts, current.allowActions)) else removed(Mirror.id(facts.key))
    }

    /** The notification with [key] is gone from the sending phone. */
    suspend fun gone(key: String) = removed(Mirror.id(key))

    /** Sends the full list of what should be mirrored now, after a reconnect or a settings change. */
    suspend fun resync(active: List<NotificationFacts>, ownPackage: String) {
        val current = settings.first()
        snapshot(active.filter { Mirror.accepts(current, it, ownPackage) }.map { Mirror.item(it, current.allowActions) })
    }

    suspend fun setSendEnabled(on: Boolean) = update { it.copy(sendEnabled = on) }

    suspend fun setAllowed(packageName: String, allowed: Boolean) = update {
        it.copy(allowedPackages = if (allowed) it.allowedPackages + packageName else it.allowedPackages - packageName)
    }

    suspend fun setSkipSilent(on: Boolean) = update { it.copy(skipSilent = on) }

    suspend fun setAllowActions(on: Boolean) = update { it.copy(allowActions = on) }

    /**
     * The user tapped Dismiss ([action] null) or a button on copy [itemId] of
     * [sourceId]'s notification: queue the command for that phone alone.
     */
    suspend fun act(sourceId: String, sourceName: String, itemId: String, action: Int?, title: String?, text: String?) {
        val command = ActionCommand(
            id = MirrorActions.newId(),
            item = itemId,
            action = action,
            title = title,
            text = text?.take(Mirror.MAX_TEXT),
            sentAt = clock.millis(),
        )
        val now = clock.millis() / 1000
        val out = Outgoing(sourceId, ACTION_TYPE, MirrorActions.encode(command), now + ACTION_LIFETIME_SECONDS)
        var queued = false
        store.updateData { state ->
            if (state.session == null) return@updateData state
            queued = true
            state.copy(mirror = state.mirror.copy(outgoing = state.mirror.outgoing + out))
        }
        if (!queued) return
        display.status(sourceId, sourceName, itemId, null)
        scheduler.send()
    }

    suspend fun setShowFromOthers(on: Boolean) {
        update { it.copy(showFromOthers = on) }
        if (!on) display.hideAll()
    }

    /** Records that [packageName] notified, at most every ten minutes, to order the app list. */
    internal suspend fun noticed(packageName: String) {
        val now = clock.millis()
        val last = store.data.first().mirror.recentPackages[packageName]
        if (last != null && now - last < 10 * 60 * 1000) return
        update { m ->
            val recent = (m.recentPackages + (packageName to now)).entries
                .sortedByDescending { it.value }.take(MAX_RECENT).associate { it.key to it.value }
            m.copy(recentPackages = recent)
        }
    }

    /** Queues a notification that may be mirrored and was posted or changed. */
    internal suspend fun posted(item: MirrorItem) = queue { p, _ ->
        p.copy(upserts = p.upserts + (item.id to item), removes = p.removes - item.id)
    }

    /** Queues the removal of a notification, if the receivers were told about it. */
    internal suspend fun removed(id: String) = queue { p, m ->
        if (id !in m.mirroredIds && id !in p.upserts) return@queue p
        p.copy(upserts = p.upserts - id, removes = if (id in m.mirroredIds) p.removes + id else p.removes)
    }

    /** Replaces everything queued with the full list of what should be mirrored now. */
    internal suspend fun snapshot(items: List<MirrorItem>) = queue { _, m ->
        if (items.isEmpty() && m.mirroredIds.isEmpty()) return@queue MirrorPending()
        MirrorPending(snapshot = true, upserts = items.associateBy { it.id })
    }

    /** Sends what is queued. Called by the worker; RETRY asks it to try again later. */
    internal suspend fun sendPending(): SyncOutcome = sendLock.withLock {
        val start = store.data.first()
        if (start.session == null) return@withLock SyncOutcome.DONE
        finishInterrupted()
        val pending = store.data.first().mirror.pending
        if (pending.isEmpty && store.data.first().mirror.outgoing.isEmpty()) return@withLock SyncOutcome.DONE
        val trust = when (val r = pairing.trust()) {
            is PairingOutcome.Success -> r.value
            is PairingOutcome.Failed -> return@withLock SyncOutcome.RETRY
        }
        if (trust.accepted.isEmpty()) {
            // No one to mirror to; a device paired later gets the next changes.
            store.updateData {
                it.copy(mirror = it.mirror.copy(pending = MirrorPending(), mirroredIds = emptySet(), outgoing = emptyList()))
            }
            return@withLock SyncOutcome.DONE
        }
        if (sendOutgoing(trust) == SyncOutcome.RETRY) return@withLock SyncOutcome.RETRY
        if (pending.isEmpty) return@withLock SyncOutcome.DONE
        val firstSeq = maxOf(start.mirror.lastSeq + 1, clock.millis())
        val batches = Mirror.batches(pending, firstSeq)
        for (batch in batches) {
            val sent = sender.send(trust, MIRROR_TYPE, Mirror.encode(batch), MIRROR_LIFETIME_SECONDS)
            if (sent is PairingOutcome.Failed) return@withLock SyncOutcome.RETRY
            store.updateData { state ->
                val m = state.mirror
                val ids = if (batch.snapshot) batch.upserts.mapTo(HashSet()) { it.id } else m.mirroredIds + batch.upserts.map { it.id } - batch.removes.toSet()
                state.copy(mirror = m.copy(mirroredIds = ids, lastSeq = batch.seq))
            }
        }
        // Changes queued meanwhile stay queued and go out in the next run.
        store.updateData { state ->
            val m = state.mirror
            if (m.pending.version == pending.version) state.copy(mirror = m.copy(pending = MirrorPending(version = pending.version))) else state
        }
        if (!store.data.first().mirror.pending.isEmpty) scheduler.send()
        SyncOutcome.DONE
    }

    /** Applies a batch another device mirrored to this one. */
    internal suspend fun received(senderId: String, senderName: String, body: ByteArray) {
        val batch = Mirror.decode(body) ?: return
        val now = clock.millis() / 1000
        var changes = emptyList<MirrorChange>()
        var show = false
        store.updateData { state ->
            if (state.session == null) return@updateData state
            val m = state.mirror
            val (known, applied) = Mirror.apply(m.received[senderId].orEmpty(), batch, now)
            changes = applied
            show = m.showFromOthers
            state.copy(mirror = m.copy(received = m.received + (senderId to known)))
        }
        if (!show) return
        for (change in changes) {
            when (change) {
                is MirrorChange.Show -> display.show(senderId, senderName, change.item)
                is MirrorChange.Hide -> display.hide(senderId, change.id)
            }
        }
    }

    /** Sends each queued command, result or text to its device; one that can't be delivered any more is dropped. */
    private suspend fun sendOutgoing(trust: Trust): SyncOutcome {
        for (out in store.data.first().mirror.outgoing) {
            val now = clock.millis() / 1000
            // No recipient means every paired device.
            val to = if (out.to == null) trust.accepted else trust.accepted.filterKeys { it == out.to }
            if (to.isNotEmpty() && out.expiresAt > now) {
                val some = Trust(trust.identity, trust.roster, to)
                val sent = sender.send(some, out.type, out.body.encodeToByteArray(), out.expiresAt - now)
                // A device the server no longer lists won't get it later either.
                if (sent is PairingOutcome.Failed && sent.error != PairingError.PEER_UNAVAILABLE) return SyncOutcome.RETRY
            }
            store.updateData { it.copy(mirror = it.mirror.copy(outgoing = it.mirror.outgoing - out)) }
        }
        return SyncOutcome.DONE
    }

    /**
     * Another phone asks this one to dismiss a notification or use one of its
     * buttons. The command is recorded before it runs, so a repeat or a crash
     * can never run it twice; the result goes back to that phone alone.
     */
    internal suspend fun command(from: String, body: ByteArray) {
        val command = MirrorActions.decodeCommand(body) ?: return
        finishInterrupted()
        val now = clock.millis() / 1000
        var fresh = false
        store.updateData { state ->
            if (state.session == null) return@updateData state
            val m = state.mirror
            val handled = MirrorActions.prune(m.handled, now)
            if (command.id in handled) return@updateData state.copy(mirror = m.copy(handled = handled))
            fresh = true
            state.copy(mirror = m.copy(handled = handled + (command.id to HandledCommand(from, command.item, null, now))))
        }
        if (!fresh) return
        val current = settings.first()
        val age = clock.millis() - command.sentAt
        val outcome = when {
            !current.sendEnabled || !current.allowActions -> ActionOutcome.NOT_ALLOWED
            age > ACTION_LIFETIME_SECONDS * 1000 || age < -MirrorActions.CLOCK_SKEW_MILLIS -> ActionOutcome.EXPIRED
            else -> try {
                if (command.action == null) {
                    executor.dismiss(command.item)
                } else {
                    executor.invoke(command.item, command.action, command.title.orEmpty(), command.text)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ActionOutcome.FAILED
            }
        }
        finish(command.id, outcome)
    }

    /** A command that started but never finished, because the app was stopped: its outcome is unknown. */
    private suspend fun finishInterrupted() {
        val cutoff = clock.millis() / 1000 - MirrorActions.RUNNING_SECONDS
        val stuck = store.data.first().mirror.handled.filterValues { it.outcome == null && it.atSeconds < cutoff }
        for (id in stuck.keys) finish(id, ActionOutcome.UNKNOWN)
    }

    private suspend fun finish(commandId: String, outcome: ActionOutcome) {
        var queued = false
        store.updateData { state ->
            val m = state.mirror
            val record = m.handled[commandId] ?: return@updateData state
            if (record.outcome != null) return@updateData state
            val now = clock.millis() / 1000
            val result = ActionResult(command = commandId, item = record.item, outcome = outcome)
            queued = true
            state.copy(
                mirror = m.copy(
                    handled = m.handled + (commandId to record.copy(outcome = outcome)),
                    outgoing = m.outgoing + Outgoing(record.from, RESULT_TYPE, MirrorActions.encode(result), now + ACTION_LIFETIME_SECONDS),
                ),
            )
        }
        if (queued) scheduler.send()
    }

    /** The sending phone answered a command: show the outcome on the copy, if it is still shown. */
    internal suspend fun result(from: String, fromName: String, body: ByteArray) {
        val result = MirrorActions.decodeResult(body) ?: return
        val state = store.data.first()
        if (!state.mirror.showFromOthers) return
        if (state.mirror.received[from]?.get(result.item)?.live != true) return
        display.status(from, fromName, result.item, result.outcome)
    }

    private suspend fun update(change: (StoredMirror) -> StoredMirror) {
        store.updateData { it.copy(mirror = change(it.mirror)) }
    }

    private suspend fun queue(change: (MirrorPending, StoredMirror) -> MirrorPending) {
        var queued = false
        store.updateData { state ->
            if (state.session == null) return@updateData state
            val m = state.mirror
            val next = change(m.pending, m)
            if (next == m.pending) return@updateData state
            queued = !next.isEmpty
            state.copy(mirror = m.copy(pending = next.copy(version = m.pending.version + 1)))
        }
        if (queued) scheduler.send()
    }

    private companion object {
        const val MAX_RECENT = 200
    }
}

internal class WorkManagerMirrorScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : MirrorScheduler {
    override fun send() {
        val request = OneTimeWorkRequest.Builder(MirrorWorker::class.java)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofSeconds(30))
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
            }
            .build()
        // A running send finishes its batch; the queued changes go in the next run.
        WorkManager.getInstance(context).enqueueUniqueWork("mirror-send", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }
}

@HiltWorker
internal class MirrorWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val mirror: MirrorRepository,
    private val sms: SmsRepository,
) : CoroutineWorker(context, params) {
    // Mirrored notifications go stale quickly; after about an hour of retries, give up.
    override suspend fun doWork(): Result {
        sms.recover()
        sms.announce()
        return mirror.sendPending().toResult(runAttemptCount, maxAttempts = 7)
    }
}
