package io.selfpush.deliveryspike

import android.content.Context
import java.security.GeneralSecurityException
import java.security.ProviderException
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
    private const val KEY_SERVER = "enrollment_server"
    private const val KEY_DEVICE_ID = "enrollment_device_id"
    private const val KEY_DEVICE_NAME = "enrollment_device_name"
    private const val KEY_USERNAME = "enrollment_username"
    private const val KEY_SEALED_TOKEN = "enrollment_sealed_token"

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

    fun clearEndpoint(context: Context) {
        preferences(context).edit().remove(KEY_ENDPOINT).apply()
    }

    data class Enrollment(val server: String, val deviceId: String, val deviceName: String, val username: String)

    /** Stores the enrollment; throws GeneralSecurityException if the token cannot be sealed. */
    fun saveEnrollment(context: Context, server: String, device: EnrolledDevice) {
        val sealed = DeviceTokenCipher.encrypt(device.token)
        preferences(context).edit()
            .putString(KEY_SERVER, server)
            .putString(KEY_DEVICE_ID, device.id)
            .putString(KEY_DEVICE_NAME, device.name)
            .putString(KEY_USERNAME, device.username)
            .putString(KEY_SEALED_TOKEN, sealed)
            .apply()
    }

    fun enrollment(context: Context): Enrollment? {
        val prefs = preferences(context)
        return Enrollment(
            server = prefs.getString(KEY_SERVER, null) ?: return null,
            deviceId = prefs.getString(KEY_DEVICE_ID, null) ?: return null,
            deviceName = prefs.getString(KEY_DEVICE_NAME, null) ?: return null,
            username = prefs.getString(KEY_USERNAME, null) ?: return null
        )
    }

    /** Returns the device token, or clears the enrollment if it can no longer be opened. */
    fun deviceToken(context: Context): String? {
        val sealed = preferences(context).getString(KEY_SEALED_TOKEN, null) ?: return null
        return try {
            DeviceTokenCipher.decrypt(sealed)
        } catch (_: GeneralSecurityException) {
            unreadableToken(context)
        } catch (_: IllegalArgumentException) {
            unreadableToken(context)
        } catch (_: ProviderException) {
            unreadableToken(context)
        }
    }

    fun clearEnrollment(context: Context) {
        preferences(context).edit()
            .remove(KEY_SERVER)
            .remove(KEY_DEVICE_ID)
            .remove(KEY_DEVICE_NAME)
            .remove(KEY_USERNAME)
            .remove(KEY_SEALED_TOKEN)
            .apply()
        DeviceTokenCipher.delete()
    }

    private fun unreadableToken(context: Context): String? {
        clearEnrollment(context)
        status(context, "Stored device credential could not be read; enroll this device again")
        return null
    }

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
        status(context, "Fetched latest item")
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
