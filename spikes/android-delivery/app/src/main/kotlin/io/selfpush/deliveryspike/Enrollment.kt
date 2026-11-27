package io.selfpush.deliveryspike

import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

internal data class EnrollmentLink(val server: String, val key: String)

internal data class EnrolledDevice(val id: String, val name: String, val username: String, val token: String)

internal data class ApiError(val code: String, val message: String)

private val KEY = Regex("^[A-Z2-7]{32}$")
private val DEVICE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
private const val MAX_TOKEN_LENGTH = 128

/** Returns the 32-character key without separators, or null if it is malformed. */
internal fun normalizedEnrollmentKey(value: String): String? =
    value.uppercase().filterNot { it == '-' || it.isWhitespace() }.takeIf(KEY::matches)

internal fun groupedEnrollmentKey(key: String): String = key.chunked(4).joinToString("-")

/** Parses selfpush://enroll?key=...&server=... links shown by the website. */
internal fun parseEnrollmentLink(value: String): EnrollmentLink? {
    val uri = try {
        URI(value.trim())
    } catch (_: URISyntaxException) {
        return null
    }
    if (!uri.scheme.equals("selfpush", ignoreCase = true) || !uri.host.equals("enroll", ignoreCase = true)) return null
    if (uri.rawUserInfo != null || uri.port != -1 || uri.rawFragment != null || !uri.rawPath.isNullOrEmpty()) return null

    val params = mutableMapOf<String, String>()
    for (pair in uri.rawQuery.orEmpty().split('&')) {
        val name = pair.substringBefore('=')
        if (name != "key" && name != "server") continue
        val decoded = try {
            URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (params.put(name, decoded) != null) return null
    }
    val server = normalizedRelayUrl(params["server"] ?: return null) ?: return null
    val key = normalizedEnrollmentKey(params["key"] ?: return null) ?: return null
    return EnrollmentLink(server, key)
}

internal fun parseExchange(body: String): EnrolledDevice? = try {
    val json = JSONObject(body)
    val device = json.getJSONObject("device")
    EnrolledDevice(
        id = device.getString("id"),
        name = device.getString("name"),
        username = json.getString("username"),
        token = json.getString("token")
    ).takeIf {
        json.getString("token_type") == "Bearer" && DEVICE_ID.matches(it.id) &&
            it.token.isNotBlank() && it.token.length <= MAX_TOKEN_LENGTH && it.token.none(Char::isWhitespace)
    }
} catch (_: JSONException) {
    null
}

internal fun apiError(body: String): ApiError? = try {
    JSONObject(body).optJSONObject("error")?.let {
        ApiError(it.optString("code"), it.optString("message").take(300))
    }
} catch (_: JSONException) {
    null
}
