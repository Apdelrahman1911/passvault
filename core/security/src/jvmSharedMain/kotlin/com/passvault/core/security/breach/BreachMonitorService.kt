package com.passvault.core.security.breach

import com.passvault.core.domain.repository.BreachLookup
import java.io.Reader
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class BreachCheckConsent { DISABLED, OPTED_IN }

enum class BreachFinding { NOT_CHECKED, PRESENT, NO_MATCH }

fun interface BreachRangeClient {
    suspend fun range(prefix: String): String
}

private const val MAX_RANGE_BYTES = 256 * 1024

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

/** Imports sorted public SHA-1:count lines. No queries are retained. */
class OfflineBreachIndex(lines: Sequence<String>) {
    private val buckets = mutableMapOf<String, MutableList<String>>()

    init {
        var previous = ""
        var consumed = 0L
        for (line in lines) {
            consumed += line.length + 1L
            require(consumed <= MAX_BUNDLE_BYTES && line.length <= MAX_RECORD_LENGTH)
            require(line.matches(RECORD))
            val hash = line.substringBefore(':')
            require(hash > previous)
            previous = hash
            if (line.substringAfter(':').toLong() > 0) {
                buckets.getOrPut(hash.take(5)) { mutableListOf() }.add(hash.drop(5))
            }
        }
    }

    internal fun suffixes(prefix: String): List<String> = buckets[prefix].orEmpty()

    companion object {
        internal const val MAX_BUNDLE_BYTES = 8L * 1024 * 1024
        private const val MAX_RECORD_LENGTH = 59

        internal fun read(reader: Reader, checkActive: () -> Unit): OfflineBreachIndex {
            val lines = sequence {
                val line = StringBuilder()
                var consumed = 0L
                var afterCarriageReturn = false
                var byte = reader.read()
                while (byte >= 0) {
                    consumed++
                    require(consumed <= MAX_BUNDLE_BYTES)
                    val char = byte.toChar()
                    val skip = afterCarriageReturn && char == '\n'
                    afterCarriageReturn = char == '\r'
                    if (!skip && (afterCarriageReturn || char == '\n')) {
                        checkActive()
                        yield(line.toString())
                        line.clear()
                    } else if (!skip) {
                        require(line.length < MAX_RECORD_LENGTH)
                        line.append(char)
                    }
                    byte = reader.read()
                }
                if (line.isNotEmpty()) yield(line.toString())
            }
            return OfflineBreachIndex(lines)
        }

        private val RECORD = Regex("[0-9A-F]{40}:[0-9]{1,18}")
    }
}

class BreachMonitorService(private val client: BreachRangeClient) {
    fun lookup(consent: BreachCheckConsent, offline: OfflineBreachIndex? = null) = BreachLookup { password ->
        val bytes = password.toUtf8ByteArray()
        try {
            when (check(bytes, consent, offline)) {
                BreachFinding.NOT_CHECKED -> null
                BreachFinding.NO_MATCH -> false
                BreachFinding.PRESENT -> true
            }
        } finally {
            bytes.fill(0)
        }
    }

    suspend fun check(
        utf8Password: ByteArray,
        consent: BreachCheckConsent = BreachCheckConsent.DISABLED,
        offline: OfflineBreachIndex? = null,
    ): BreachFinding {
        if (offline == null && consent != BreachCheckConsent.OPTED_IN) return BreachFinding.NOT_CHECKED
        val digest = MessageDigest.getInstance("SHA-1").digest(utf8Password)
        try {
            fun digit(index: Int): Char {
                val shift = if (index % 2 == 0) 4 else 0
                return "0123456789ABCDEF"[(digest[index / 2].toInt() ushr shift) and 15]
            }
            val prefix = CharArray(5, ::digit).concatToString()
            val suffix = ByteArray(35) { digit(it + 5).code.toByte() }
            try {
                val candidates = offline?.suffixes(prefix)?.asSequence() ?: client.range(prefix)
                    .also { require(it.length <= MAX_RANGE_BYTES && it.isNotBlank()) { "Invalid range response" } }
                    .lineSequence().filter(String::isNotBlank).map { line ->
                        require(line.matches(RANGE_RECORD)) { "Invalid range response" }
                        line
                    }.filter { it.substringAfter(':').toLong() > 0 }.map { it.substringBefore(':').uppercase() }
                val found = candidates.fold(false) { matched, candidate ->
                    matched or MessageDigest.isEqual(suffix, candidate.encodeToByteArray())
                }
                return if (found) BreachFinding.PRESENT else BreachFinding.NO_MATCH
            } finally {
                suffix.fill(0)
            }
        } finally {
            digest.fill(0)
        }
    }

    private companion object {
        val RANGE_RECORD = Regex("[0-9A-Fa-f]{35}:[0-9]{1,18}")
    }
}
