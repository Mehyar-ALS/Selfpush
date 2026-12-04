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
)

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
            !(facts.title.isNullOrBlank() && facts.text.isNullOrBlank())
    }

    fun item(facts: NotificationFacts) = MirrorItem(
        id = id(facts.key),
        pkg = facts.packageName,
        app = facts.appName.take(MAX_TITLE),
        title = facts.title?.take(MAX_TITLE),
        text = facts.text?.take(MAX_TEXT),
        postedAt = facts.postedAtMillis,
        private = facts.visibility == 0,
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
    val pending: MirrorPending = MirrorPending(),
    /** Items the receivers were last told are active. */
    val mirroredIds: Set<String> = emptySet(),
    val lastSeq: Long = 0,
    /** Per sending device, what this device knows about its items. */
    val received: Map<String, Map<String, KnownItem>> = emptyMap(),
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
    private val clock: Clock,
) {
    private val sendLock = Mutex()

    val settings: Flow<MirrorSettings> = store.data.map { state ->
        val m = state.mirror
        MirrorSettings(m.sendEnabled, m.allowedPackages, m.skipSilent, m.showFromOthers, m.recentPackages)
    }.distinctUntilChanged()

    /** How many devices this one would mirror to. */
    val pairedCount: Flow<Int> = store.data.map { it.pairedDevices.size }.distinctUntilChanged()

    /** The listener saw [facts] posted or changed: mirror it, or remove it if it no longer qualifies. */
    suspend fun observed(facts: NotificationFacts, ownPackage: String) {
        if (facts.packageName != ownPackage) noticed(facts.packageName)
        if (Mirror.accepts(settings.first(), facts, ownPackage)) posted(Mirror.item(facts)) else removed(Mirror.id(facts.key))
    }

    /** The notification with [key] is gone from the sending phone. */
    suspend fun gone(key: String) = removed(Mirror.id(key))

    /** Sends the full list of what should be mirrored now, after a reconnect or a settings change. */
    suspend fun resync(active: List<NotificationFacts>, ownPackage: String) {
        val current = settings.first()
        snapshot(active.filter { Mirror.accepts(current, it, ownPackage) }.map(Mirror::item))
    }

    suspend fun setSendEnabled(on: Boolean) = update { it.copy(sendEnabled = on) }

    suspend fun setAllowed(packageName: String, allowed: Boolean) = update {
        it.copy(allowedPackages = if (allowed) it.allowedPackages + packageName else it.allowedPackages - packageName)
    }

    suspend fun setSkipSilent(on: Boolean) = update { it.copy(skipSilent = on) }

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
        val pending = start.mirror.pending
        if (pending.isEmpty) return@withLock SyncOutcome.DONE
        val trust = when (val r = pairing.trust()) {
            is PairingOutcome.Success -> r.value
            is PairingOutcome.Failed -> return@withLock SyncOutcome.RETRY
        }
        if (trust.accepted.isEmpty()) {
            // No one to mirror to; a device paired later gets the next changes.
            store.updateData { it.copy(mirror = it.mirror.copy(pending = MirrorPending(), mirroredIds = emptySet())) }
            return@withLock SyncOutcome.DONE
        }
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
) : CoroutineWorker(context, params) {
    // Mirrored notifications go stale quickly; after about an hour of retries, give up.
    override suspend fun doWork() = mirror.sendPending().toResult(runAttemptCount, maxAttempts = 7)
}
