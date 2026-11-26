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
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class FetchItemWorker(
    appContext: android.content.Context,
    params: WorkerParameters
) : Worker(appContext, params) {
    override fun doWork(): Result {
        val itemId = inputData.getString(ITEM_ID)
            ?: return fail("Fetch skipped: missing item reference")
        if (!ITEM_ID_PATTERN.matches(itemId)) {
            return fail("Fetch skipped: invalid item reference")
        }

        val baseUrl = normalizedRelayUrl(SpikeStore.relayUrl(applicationContext))
            ?: return fail("Fetch failed: relay URL is invalid")
        val token = SpikeStore.relayToken(applicationContext)
        if (token.length < 32) return fail("Fetch failed: relay token is missing")

        val connection = URL("$baseUrl/v1/items/$itemId").openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.requestMethod = "GET"
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.setRequestProperty("Accept", "application/json")

        return try {
            val status = connection.responseCode
            when {
                status in 200..299 -> {
                    val json = JSONObject(readBounded(connection.inputStream))
                    val title = json.getString("title").take(160)
                    val body = json.getString("body").take(4_000)
                    SpikeStore.saveFetchedItem(applicationContext, title, body)
                    notifyFetchedItem(itemId, title, body)
                    Result.success()
                }
                status >= 500 -> {
                    SpikeStore.status(applicationContext, "Relay returned HTTP $status; retry scheduled")
                    Result.retry()
                }
                else -> fail("Fetch failed: relay returned HTTP $status")
            }
        } catch (error: IOException) {
            SpikeStore.status(applicationContext, "Relay unavailable; retry scheduled")
            Result.retry()
        } catch (error: JSONException) {
            fail("Fetch failed: relay returned invalid item data")
        } finally {
            connection.disconnect()
        }
    }

    private fun notifyFetchedItem(itemId: String, title: String, body: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            applicationContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        val notification = Notification.Builder(applicationContext, MainActivity.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Fetched from relay: $title")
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

    private fun readBounded(input: java.io.InputStream): String {
        input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(4_096)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (output.size() + count > MAX_RESPONSE_BYTES) {
                    throw IOException("Relay item exceeded response limit")
                }
                output.write(buffer, 0, count)
            }
            return output.toString(Charsets.UTF_8.name())
        }
    }

    companion object {
        const val ITEM_ID = "item_id"
        private const val MAX_RESPONSE_BYTES = 16 * 1024
        private val ITEM_ID_PATTERN = Regex("^[A-Za-z0-9_-]{22}$")
    }
}
