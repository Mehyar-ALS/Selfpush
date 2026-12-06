package mby.selfpush.core.data

import android.content.Context
import android.os.Build
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Duration
import javax.inject.Inject

/** Asks for inbox work to run soon, with network, retrying while offline. */
interface InboxScheduler {
    fun sync()

    /** Syncs once [delay] has passed, such as when the time to undo a delete ends. */
    fun syncAfter(delay: Duration) = sync()

    fun sendOutbox()
}

internal class WorkManagerInboxScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : InboxScheduler {
    override fun sync() = enqueue("inbox-sync", SyncWorker::class.java)

    // Its own name, so an immediate sync does not replace it, and a newer delete replaces an older wait.
    override fun syncAfter(delay: Duration) = enqueue("inbox-sync-later", SyncWorker::class.java, delay)

    // Replacing a run that is mid-upload is safe: the next run resends under the same key.
    override fun sendOutbox() = enqueue("outbox-send", OutboxWorker::class.java)

    private fun enqueue(name: String, worker: Class<out CoroutineWorker>, delay: Duration = Duration.ZERO) {
        val request = OneTimeWorkRequest.Builder(worker)
            .setInitialDelay(delay)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofSeconds(30))
            .apply {
                // Before Android 12 expedited work needs a foreground notification; plain work is fine there.
                // Delayed work cannot be expedited.
                if (delay.isZero && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
            }
            .build()
        // Each run reads the current state, so the newest request can replace an older one.
        WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request)
    }
}

@HiltWorker
internal class SyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val engine: SyncEngine,
) : CoroutineWorker(context, params) {
    override suspend fun doWork() = engine.sync().toResult(runAttemptCount)
}

@HiltWorker
internal class OutboxWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val engine: OutboxEngine,
) : CoroutineWorker(context, params) {
    // No attempt limit: a send gives up on its own once its key is about to expire.
    override suspend fun doWork() = engine.drain().toResult(runAttemptCount, maxAttempts = Int.MAX_VALUE)
}

// With exponential backoff from 30 s, 12 attempts keep trying for about a day.
internal fun SyncOutcome.toResult(attempts: Int, maxAttempts: Int = 12): ListenableWorker.Result = when (this) {
    SyncOutcome.DONE -> ListenableWorker.Result.success()
    SyncOutcome.RETRY -> if (attempts < maxAttempts) ListenableWorker.Result.retry() else ListenableWorker.Result.failure()
    SyncOutcome.FAILED -> ListenableWorker.Result.failure()
}
