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
        RegisterEndpointWorker.enqueue(this)
    }

    override fun onMessage(message: PushMessage, instance: String) {
        val hint = hintFromPush(message)
        if (hint == null) {
            val status = if (message.decrypted) {
                "Push received with invalid item reference"
            } else {
                "Unencrypted or undecryptable push has an invalid item reference"
            }
            SpikeStore.status(this, status)
            return
        }

        val pushType = when {
            hint.kind == HintKind.PUSH -> "Note hint"
            message.decrypted -> "Push"
            else -> "Unencrypted test push"
        }
        SpikeStore.status(this, "$pushType received; durable fetch queued")
        val request = OneTimeWorkRequestBuilder<FetchItemWorker>()
            .setInputData(
                Data.Builder()
                    .putString(FetchItemWorker.KIND, hint.kind.name)
                    .putString(FetchItemWorker.ITEM_ID, hint.id)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(this)
            .enqueueUniqueWork("fetch-${hint.kind.name}-${hint.id}", ExistingWorkPolicy.KEEP, request)
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        SpikeStore.status(this, "UnifiedPush registration failed: $reason")
    }

    override fun onUnregistered(instance: String) {
        SpikeStore.clearEndpoint(this)
        SpikeStore.status(this, "UnifiedPush registration removed")
        RegisterEndpointWorker.enqueue(this)
    }

    override fun onTempUnavailable(instance: String) {
        SpikeStore.status(this, "UnifiedPush distributor temporarily unavailable")
    }
}

internal val HINT_ID = Regex("^[A-Za-z0-9_-]{22}$")

/** A note from the Selfpush server, or a synthetic item from the test relay. */
internal enum class HintKind { PUSH, ITEM }

internal data class PushHint(val kind: HintKind, val id: String)

internal fun hintFromPush(message: PushMessage): PushHint? {
    // Hints carry only an ID; the content is fetched with the device credential.
    return try {
        val json = JSONObject(message.content.toString(Charsets.UTF_8))
        val (kind, id) = when {
            json.has("push_id") -> HintKind.PUSH to json.opt("push_id")
            else -> HintKind.ITEM to json.opt("item_id")
        }
        (id as? String)?.takeIf(HINT_ID::matches)?.let { PushHint(kind, it) }
    } catch (_: JSONException) {
        null
    }
}
