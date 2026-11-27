package io.selfpush.deliveryspike

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

class FetchItemWorker(
    appContext: android.content.Context,
    params: WorkerParameters
) : Worker(appContext, params) {
    override fun doWork(): Result {
        val itemId = inputData.getString(ITEM_ID)
            ?: return fail("Fetch skipped: missing item reference")
        if (!HINT_ID.matches(itemId)) {
            return fail("Fetch skipped: invalid item reference")
        }
        val kind = inputData.getString(KIND)?.let { runCatching { HintKind.valueOf(it) }.getOrNull() }
            ?: HintKind.ITEM

        val enrollment = SpikeStore.enrollment(applicationContext)
        val baseUrl: String
        val token: String
        if (enrollment != null) {
            baseUrl = enrollment.server
            token = SpikeStore.deviceToken(applicationContext)
                ?: return Result.failure()
        } else if (kind == HintKind.PUSH) {
            return fail("Note not fetched: this phone is not enrolled")
        } else {
            baseUrl = normalizedRelayUrl(SpikeStore.relayUrl(applicationContext))
                ?: return fail("Fetch failed: relay URL is invalid")
            token = SpikeStore.relayToken(applicationContext)
            if (token.length < 32) return fail("Fetch failed: relay token is missing")
        }
        val path = if (kind == HintKind.PUSH) "/api/v1/pushes/$itemId" else "/v1/items/$itemId"

        return try {
            val response = SelfpushApi.call(baseUrl, "GET", path, token)
            val status = response.status
            when {
                status in 200..299 -> {
                    val json = JSONObject(response.body)
                    val title = json.getString("title").take(160)
                        .ifBlank { if (kind == HintKind.PUSH) "Note" else "" }
                    val body = json.getString("body").take(4_000)
                    SpikeStore.saveFetchedItem(applicationContext, title, body)
                    notifyFetchedItem(itemId, kind, title, body)
                    Result.success()
                }
                enrollment != null && status == 401 && response.error?.code == "DEVICE_REVOKED" -> {
                    SpikeStore.clearEnrollment(applicationContext)
                    fail("Fetch failed: this device was revoked; enroll it again with a new key")
                }
                kind == HintKind.PUSH && status == 404 -> fail("Note is no longer available on the server")
                status >= 500 -> {
                    SpikeStore.status(applicationContext, "Server returned HTTP $status; retry scheduled")
                    Result.retry()
                }
                else -> fail("Fetch failed: server returned HTTP $status")
            }
        } catch (error: IOException) {
            SpikeStore.status(applicationContext, "Server unavailable; retry scheduled")
            Result.retry()
        } catch (error: JSONException) {
            fail("Fetch failed: server returned invalid data")
        }
    }

    private fun notifyFetchedItem(itemId: String, kind: HintKind, title: String, body: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            applicationContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        val notification = Notification.Builder(applicationContext, MainActivity.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(if (kind == HintKind.PUSH) title else "Fetched from relay: $title")
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .build()
        val notificationId = Base64.decode(itemId, Base64.URL_SAFE or Base64.NO_WRAP)
            .contentHashCode()
        applicationContext.getSystemService(NotificationManager::class.java)
            .notify(notificationId, notification)
    }

    private fun fail(message: String): Result {
        SpikeStore.status(applicationContext, message)
        return Result.failure()
    }

    companion object {
        const val ITEM_ID = "item_id"
        const val KIND = "kind"
    }
}
