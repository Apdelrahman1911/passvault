package com.passvault.core.devtools

import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

enum class AuditEvent { SSH, MCP, API }
data class AuditEntry(
    val index: Long, val time: Instant, val event: AuditEvent, val allowed: Boolean, val digest: String,
)

/** A broker may provide its keystore-backed MAC key and a synchronous durable append operation. */
class AuditTrail(
    private val key: SecretKey = KeyGenerator.getInstance("HmacSHA256").generateKey(),
    private val append: (AuditEntry) -> Unit = {},
) {
    private val records = mutableListOf<AuditEntry>()

    @Synchronized
    fun record(event: AuditEvent, allowed: Boolean) {
        check(records.size < 65536) { "audit capacity exhausted" }
        val record = AuditEntry(records.size.toLong(), Instant.now(), event, allowed, "")
        val entry = record.copy(digest = authenticate(records.lastOrNull()?.digest.orEmpty(), record))
        append(entry)
        records.add(entry)
    }

    @Synchronized
    fun snapshot(): List<AuditEntry> = records.toList()

    @Synchronized
    fun verify(entries: List<AuditEntry>): Boolean {
        var previous = ""
        return entries.size == records.size && entries.withIndex().all { (index, entry) ->
            val expected = authenticate(previous, entry).toByteArray()
            previous = entry.digest
            entry.index == index.toLong() && MessageDigest.isEqual(expected, entry.digest.toByteArray())
        } && previous == records.lastOrNull()?.digest.orEmpty()
    }

    private fun authenticate(previous: String, entry: AuditEntry): String {
        val message = "$previous|${entry.index}|${entry.time}|${entry.event}|${entry.allowed}"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        return HexFormat.of().formatHex(mac.doFinal(message.toByteArray()))
    }
}
