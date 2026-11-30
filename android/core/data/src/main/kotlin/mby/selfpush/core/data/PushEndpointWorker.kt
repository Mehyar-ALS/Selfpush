package mby.selfpush.core.data

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Duration
import javax.inject.Inject

/** Asks for the push endpoint to be sent to the server soon. */
internal fun interface PushEndpointScheduler {
    fun schedule()
}

internal class WorkManagerPushEndpointScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : PushEndpointScheduler {
    override fun schedule() {
        val request = OneTimeWorkRequestBuilder<PushEndpointWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofSeconds(30))
            .build()
        // The worker reads the endpoint when it runs, so a newer request can replace an older one.
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    private companion object {
        const val WORK_NAME = "push-endpoint"
    }
}

@HiltWorker
internal class PushEndpointWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val push: PushRepository,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = when (push.syncEndpoint()) {
        SyncOutcome.DONE -> Result.success()
        SyncOutcome.RETRY -> if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        SyncOutcome.FAILED -> Result.failure()
    }

    private companion object {
        // With exponential backoff from 30 s this keeps trying for about a day.
        const val MAX_ATTEMPTS = 12
    }
}
