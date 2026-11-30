package mby.selfpush.core.model

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

/** What a `selfpush://enroll` link from the website carries. */
data class EnrollmentLink(val server: String, val key: String)

private val KEY = Regex("^[A-Z2-7]{32}$")

/** Returns the 32-character key without separators, or null if it is malformed. */
fun normalizedEnrollmentKey(value: String): String? =
    value.uppercase().filterNot { it == '-' || it.isWhitespace() }.takeIf(KEY::matches)

/** Formats a key the way the website shows it: ABCD-EFGH-... */
fun groupedEnrollmentKey(key: String): String = key.chunked(4).joinToString("-")

/**
 * Parses `selfpush://enroll?key=...&server=...`. Any app can send such a
 * link, so callers only fill in the form with it and wait for a tap.
 */
fun parseEnrollmentLink(value: String, allowPrivateHttp: Boolean = false): EnrollmentLink? {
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
    val server = normalizedServerUrl(params["server"] ?: return null, allowPrivateHttp) ?: return null
    val key = normalizedEnrollmentKey(params["key"] ?: return null) ?: return null
    return EnrollmentLink(server, key)
}

/**
 * Returns `scheme://host[:port]` for a Selfpush server address, or null.
 * HTTPS only, unless [allowPrivateHttp] permits plain HTTP to a private
 * address (debug builds, for a server on the local network).
 */
fun normalizedServerUrl(value: String, allowPrivateHttp: Boolean = false): String? {
    val trimmed = value.trim()
    val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
    val uri = try {
        URI(withScheme)
    } catch (_: URISyntaxException) {
        return null
    }
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase() ?: return null

    if (scheme != "http" && scheme != "https") return null
    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
    val path = uri.rawPath.orEmpty()
    if (path.isNotEmpty() && path != "/") return null
    if (scheme == "http" && !(allowPrivateHttp && isPrivateHost(host))) return null

    return "$scheme://$host${uri.port.takeIf { it != -1 }?.let { ":$it" }.orEmpty()}"
}

private fun isPrivateHost(host: String): Boolean {
    if (host == "localhost" || host.endsWith(".local")) return true

    val octets = host.split('.').mapNotNull(String::toIntOrNull)
    if (octets.size != 4 || octets.any { it !in 0..255 }) return false

    return when {
        octets[0] == 10 -> true
        octets[0] == 127 -> true
        octets[0] == 192 && octets[1] == 168 -> true
        octets[0] == 172 && octets[1] in 16..31 -> true
        octets[0] == 169 && octets[1] == 254 -> true
        else -> false
    }
}
