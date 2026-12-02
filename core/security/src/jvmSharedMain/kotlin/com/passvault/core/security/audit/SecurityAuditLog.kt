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
data class AuditCheckpoint(val count: Int, val digest: String)

/** Single stream. Persist the checkpoint separately in authenticated device storage. */
class SecurityAuditLog {
    private val entries = mutableListOf<AuditEntry>()

    @Synchronized
    fun append(event: SecurityEvent, timeMillis: Long, operation: UUID? = null) {
        val digest = hash(checkpoint().digest, event, timeMillis, operation)
        entries += AuditEntry(event, timeMillis, digest, operation)
    }

    @Synchronized
    fun snapshot(): List<AuditEntry> = entries.toList()

    @Synchronized
    fun checkpoint() = AuditCheckpoint(entries.size, entries.lastOrNull()?.digest ?: GENESIS)

    companion object {
        private val GENESIS = "00".repeat(32)

        fun restore(snapshot: List<AuditEntry>, trusted: AuditCheckpoint): SecurityAuditLog {
            val copy = snapshot.toList()
            require(verifyChainIntegrity(copy, trusted)) { "Audit checkpoint mismatch" }
            return SecurityAuditLog().apply { entries.addAll(copy) }
        }

        fun verifyChainIntegrity(entries: List<AuditEntry>, trusted: AuditCheckpoint): Boolean {
            var previous = GENESIS
            for (entry in entries) {
                previous = hash(previous, entry.event, entry.timeMillis, entry.operation)
                if (previous != entry.digest) return false
            }
            return entries.size == trusted.count && previous == trusted.digest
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
