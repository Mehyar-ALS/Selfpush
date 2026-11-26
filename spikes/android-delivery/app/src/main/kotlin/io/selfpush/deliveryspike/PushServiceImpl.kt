package io.selfpush.deliveryspike

import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import org.json.JSONException
import org.json.JSONObject
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import java.util.concurrent.TimeUnit

class PushServiceImpl : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        SpikeStore.saveEndpoint(this, endpoint.url)
    }

    override fun onMessage(message: PushMessage, instance: String) {
        if (!message.decrypted) {
            SpikeStore.status(this, "Push payload could not be decrypted; fetch skipped")
            return
        }

        val itemId = try {
            JSONObject(message.content.toString(Charsets.UTF_8)).getString("item_id")
        } catch (_: JSONException) {
            SpikeStore.status(this, "Push received with invalid item reference")
            return
        }
        if (!ITEM_ID.matches(itemId)) {
            SpikeStore.status(this, "Push received with invalid item reference")
            return
        }

        SpikeStore.status(this, "Push received; durable fetch queued")
        val request = OneTimeWorkRequestBuilder<FetchItemWorker>()
            .setInputData(Data.Builder().putString(FetchItemWorker.ITEM_ID, itemId).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(this)
            .enqueueUniqueWork("fetch-$itemId", ExistingWorkPolicy.KEEP, request)
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        SpikeStore.status(this, "UnifiedPush registration failed: $reason")
    }

    override fun onUnregistered(instance: String) {
        SpikeStore.status(this, "UnifiedPush registration removed")
    }

    override fun onTempUnavailable(instance: String) {
        SpikeStore.status(this, "UnifiedPush distributor temporarily unavailable")
    }

    companion object {
        private val ITEM_ID = Regex("^[A-Za-z0-9_-]{22}$")
    }
}
