package com.passvault.core.security.breach

import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal actual fun breachSha1(password: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(password)

class HttpsBreachRangeClient : BreachRangeClient {
    override suspend fun range(prefix: String): String = withContext(Dispatchers.IO) {
        require(prefix.matches(Regex("[0-9A-F]{5}")))
        val connection = URI("https://api.pwnedpasswords.com/range/$prefix").toURL()
            .openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.setRequestProperty("Add-Padding", "true")
            check(connection.responseCode == 200) { "Range request unavailable" }
            connection.inputStream.buffered().use { input ->
                val buffer = ByteArray(MAX_RANGE_BYTES + 1)
                var size = 0
                while (size < buffer.size) {
                    val count = input.read(buffer, size, buffer.size - size)
                    if (count < 0) break
                    size += count
                }
                check(size < buffer.size) { "Range response too large" }
                buffer.decodeToString(0, size, throwOnInvalidSequence = true)
            }
        } finally {
            connection.disconnect()
        }
    }
}
