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
        val itemId = itemIdFromPush(message)
        if (itemId == null) {
            val status = if (message.decrypted) {
                "Push received with invalid item reference"
            } else {
                "Unencrypted or undecryptable push has an invalid item reference"
            }
            SpikeStore.status(this, status)
            return
        }

        val pushType = if (message.decrypted) "Push" else "Unencrypted test push"
        SpikeStore.status(this, "$pushType received; durable fetch queued")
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
}

private val ITEM_ID = Regex("^[A-Za-z0-9_-]{22}$")

internal fun itemIdFromPush(message: PushMessage): String? {
    // This disposable spike accepts unencrypted item IDs, never personal content.
    return try {
        val itemId = JSONObject(message.content.toString(Charsets.UTF_8)).opt("item_id") as? String
            ?: return null
        itemId.takeIf(ITEM_ID::matches)
    } catch (_: JSONException) {
        null
    }
}
