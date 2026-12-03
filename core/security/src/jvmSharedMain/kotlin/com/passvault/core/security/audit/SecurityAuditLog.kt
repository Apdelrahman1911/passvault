package com.passvault.core.security.audit

import java.util.UUID
import java.nio.ByteBuffer
import java.security.MessageDigest

enum class SecurityEvent {
    UNLOCK, UNLOCK_FAILED, LOCK, VEK_ROTATED, KDF_CHANGED, EXPORT, BACKUP, RESTORE, SHARE, REVOKE,
    EMERGENCY_ENROLL, EMERGENCY_REQUEST, EMERGENCY_DENY, EMERGENCY_APPROVE, EMERGENCY_RELEASE,
    BREACH_CHECK, ITEM_REVEAL,
}

data class AuditEntry(val event: SecurityEvent, val timeMillis: Long, val digest: String, val operation: UUID? = null)
data class AuditCheckpoint(val count: Int, val digest: String, val precedingDigest: String = "00".repeat(32))

/** Single stream. Persist the checkpoint separately in authenticated device storage. */
class SecurityAuditLog {
    private val entries = ArrayDeque<AuditEntry>()
    private var precedingDigest = GENESIS

    @Synchronized
    fun append(event: SecurityEvent, timeMillis: Long, operation: UUID? = null) {
        val digest = hash(checkpoint().digest, event, timeMillis, operation)
        retain(AuditEntry(event, timeMillis, digest, operation))
    }

    private fun retain(entry: AuditEntry) {
        if (entries.size == RETENTION) precedingDigest = entries.removeFirst().digest
        entries += entry
    }

    @Synchronized
    fun snapshot(): List<AuditEntry> = entries.toList()

    @Synchronized
    fun checkpoint() = AuditCheckpoint(entries.size, entries.lastOrNull()?.digest ?: precedingDigest, precedingDigest)

    companion object {
        internal const val RETENTION = 4096
        private val GENESIS = "00".repeat(32)

        fun restore(snapshot: List<AuditEntry>, trusted: AuditCheckpoint): SecurityAuditLog {
            val restored = SecurityAuditLog()
            restored.precedingDigest = trusted.precedingDigest
            require(verify(snapshot, trusted, restored::retain)) { "Audit checkpoint mismatch" }
            return restored
        }

        fun verifyChainIntegrity(entries: List<AuditEntry>, trusted: AuditCheckpoint): Boolean =
            verify(entries, trusted) {}

        private inline fun verify(
            entries: List<AuditEntry>,
            trusted: AuditCheckpoint,
            accept: (AuditEntry) -> Unit,
        ): Boolean {
            if (entries.size != trusted.count) return false
            var previous = trusted.precedingDigest
            val valid = entries.all { entry ->
                previous = hash(previous, entry.event, entry.timeMillis, entry.operation)
                val matches = previous == entry.digest
                if (matches) accept(entry)
                matches
            }
            return valid && previous == trusted.digest
        }

        private fun hash(previous: String, event: SecurityEvent, time: Long, operation: UUID?): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(previous.hexToByteArray())
            digest.update(ByteBuffer.allocate(8).putLong(time).array())
            digest.update(event.name.encodeToByteArray())
            if (operation != null) {
                digest.update(0.toByte())
                digest.update(ByteBuffer.allocate(16).putLong(operation.mostSignificantBits)
                    .putLong(operation.leastSignificantBits).array())
            }
            return digest.digest().toHexString()
        }
    }
}
