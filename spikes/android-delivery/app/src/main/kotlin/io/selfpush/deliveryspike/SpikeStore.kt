package io.selfpush.deliveryspike

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal object SpikeStore {
    private const val PREFERENCES = "delivery_spike"
    private const val KEY_RELAY_URL = "relay_url"
    private const val KEY_RELAY_TOKEN = "relay_token"
    private const val KEY_ENDPOINT = "endpoint"
    private const val KEY_STATUS = "status"
    private const val KEY_STATUS_AT = "status_at"
    private const val KEY_LAST_TITLE = "last_title"
    private const val KEY_LAST_BODY = "last_body"

    // Public value shared with relay/main.go; synthetic LAN testing only.
    const val TEST_RELAY_TOKEN = "selfpush-delivery-spike-test-token-not-secret"

    private val timestampFormat = DateTimeFormatter
        .ofPattern("yyyy-MM-dd HH:mm:ss z")
        .withZone(ZoneId.systemDefault())

    fun saveRelay(context: Context, url: String, token: String) {
        preferences(context).edit()
            .putString(KEY_RELAY_URL, url)
            .putString(KEY_RELAY_TOKEN, token)
            .apply()
    }

    fun relayUrl(context: Context): String =
        preferences(context).getString(KEY_RELAY_URL, "").orEmpty()

    fun relayToken(context: Context): String =
        preferences(context).getString(KEY_RELAY_TOKEN, null) ?: TEST_RELAY_TOKEN

    fun saveEndpoint(context: Context, endpoint: String) {
        preferences(context).edit().putString(KEY_ENDPOINT, endpoint).apply()
        status(context, "UnifiedPush registration received")
    }

    fun endpoint(context: Context): String =
        preferences(context).getString(KEY_ENDPOINT, "").orEmpty()

    fun status(context: Context, message: String) {
        preferences(context).edit()
            .putString(KEY_STATUS, message)
            .putLong(KEY_STATUS_AT, System.currentTimeMillis())
            .apply()
    }

    fun saveFetchedItem(context: Context, title: String, body: String) {
        preferences(context).edit()
            .putString(KEY_LAST_TITLE, title)
            .putString(KEY_LAST_BODY, body)
            .apply()
        status(context, "Fetched item from relay")
    }

    fun statusText(context: Context): String {
        val prefs = preferences(context)
        val message = prefs.getString(KEY_STATUS, "No push received yet").orEmpty()
        val timestamp = prefs.getLong(KEY_STATUS_AT, 0)
        return if (timestamp == 0L) {
            message
        } else {
            "$message\n${timestampFormat.format(Instant.ofEpochMilli(timestamp))}"
        }
    }

    fun lastItemText(context: Context): String {
        val prefs = preferences(context)
        val title = prefs.getString(KEY_LAST_TITLE, "").orEmpty()
        val body = prefs.getString(KEY_LAST_BODY, "").orEmpty()
        return if (title.isBlank() && body.isBlank()) {
            "No item fetched yet"
        } else {
            "$title\n$body"
        }
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}
