package io.selfpush.deliveryspike

import android.net.Uri

internal fun normalizedRelayUrl(value: String): String? {
    val uri = Uri.parse(value.trim())
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase() ?: return null

    if (scheme != "http" && scheme != "https") return null
    if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
    val path = uri.path.orEmpty()
    if (path.isNotEmpty() && path != "/") return null
    if (scheme == "http" && !isPrivateTestHost(host)) return null

    return "${scheme}://$host${uri.port.takeIf { it != -1 }?.let { ":$it" }.orEmpty()}"
}

private fun isPrivateTestHost(host: String): Boolean {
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
