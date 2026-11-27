package io.selfpush.deliveryspike

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

internal class ApiResponse(val status: Int, val body: String) {
    val error: ApiError? get() = apiError(body)
}

internal object SelfpushApi {
    // A note body can be 10,000 characters, which JSON-escaped may exceed 40 KiB.
    private const val MAX_RESPONSE_BYTES = 128 * 1024

    /** Performs a blocking request; call it off the main thread. */
    fun call(baseUrl: String, method: String, path: String, token: String? = null, json: JSONObject? = null): ApiResponse {
        val connection = URL(baseUrl + path).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = method
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("Accept", "application/json")
            if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
            if (json != null) {
                val bytes = json.toString().toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            return ApiResponse(status, stream?.let(::readBounded).orEmpty())
        } finally {
            connection.disconnect()
        }
    }

    private fun readBounded(input: InputStream): String {
        input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(4_096)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (output.size() + count > MAX_RESPONSE_BYTES) {
                    throw IOException("Response exceeded size limit")
                }
                output.write(buffer, 0, count)
            }
            return output.toString(Charsets.UTF_8.name())
        }
    }
}
