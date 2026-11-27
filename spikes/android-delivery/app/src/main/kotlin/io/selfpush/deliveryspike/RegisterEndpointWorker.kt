package io.selfpush.deliveryspike

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Tells the enrolled server the current UnifiedPush endpoint, or that there is none. */
class RegisterEndpointWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {
    override fun doWork(): Result {
        val enrollment = SpikeStore.enrollment(applicationContext) ?: return Result.success()
        val token = SpikeStore.deviceToken(applicationContext) ?: return Result.failure()
        // Reads the endpoint at run time, so the newest one wins when work is replaced.
        val endpoint = SpikeStore.endpoint(applicationContext)
        val path = "/api/v1/devices/${enrollment.deviceId}/push-endpoint"

        return try {
            val response = if (endpoint.isBlank()) {
                SelfpushApi.call(enrollment.server, "DELETE", path, token)
            } else {
                SelfpushApi.call(enrollment.server, "PUT", path, token, JSONObject().put("endpoint", endpoint))
            }
            val status = response.status
            when {
                status == 204 -> {
                    val message = if (endpoint.isBlank()) "Push registration removed from server" else "Push registered with server"
                    SpikeStore.status(applicationContext, message)
                    Result.success()
                }
                status == 401 && response.error?.code == "DEVICE_REVOKED" -> {
                    SpikeStore.clearEnrollment(applicationContext)
                    fail("Push registration failed: this device was revoked; enroll it again with a new key")
                }
                status >= 500 -> {
                    SpikeStore.status(applicationContext, "Server returned HTTP $status; push registration will retry")
                    Result.retry()
                }
                else -> fail("Push registration failed: " + (response.error?.message ?: "HTTP $status"))
            }
        } catch (_: IOException) {
            SpikeStore.status(applicationContext, "Server unavailable; push registration will retry")
            Result.retry()
        }
    }

    private fun fail(message: String): Result {
        SpikeStore.status(applicationContext, message)
        return Result.failure()
    }

    companion object {
        fun enqueue(context: Context) {
            if (SpikeStore.enrollment(context) == null) return
            val request = OneTimeWorkRequestBuilder<RegisterEndpointWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("push-endpoint", ExistingWorkPolicy.REPLACE, request)
        }
    }
}
