package com.passvault.shared.expansion

import com.passvault.core.security.recovery.EncryptedRecoveryState
import kotlin.time.Clock
import kotlin.time.Instant

internal enum class AuditCategory { Security, Vault, Sync, Api }

internal enum class ExpansionEvent(val category: AuditCategory, val wire: String) {
    RecoveryGenerated(AuditCategory.Security, "recovery.generated"),
    RecoveryVerified(AuditCategory.Security, "recovery.verified"),
    RecoveryRevoked(AuditCategory.Security, "recovery.revoked"),
    EmergencyEnrolled(AuditCategory.Security, "emergency.enrolled"),
    EmergencyRequested(AuditCategory.Security, "emergency.requested"),
    EmergencyApproved(AuditCategory.Security, "emergency.approved"),
    EmergencyDenied(AuditCategory.Security, "emergency.denied"),
    EmergencyCancelled(AuditCategory.Security, "emergency.cancelled"),
    EmergencyRevoked(AuditCategory.Security, "emergency.revoked"),
    Backup(AuditCategory.Vault, "backup.run"),
    ShareCreated(AuditCategory.Vault, "share.created"),
    ShareImported(AuditCategory.Vault, "share.imported"),
    SyncConfigured(AuditCategory.Sync, "sync.configured"),
    SyncRun(AuditCategory.Sync, "sync.run"),
    SyncPaired(AuditCategory.Sync, "sync.paired"),
    SyncRevoked(AuditCategory.Sync, "sync.revoked"),
    ApiRequest(AuditCategory.Api, "api.request"),
}

internal enum class AuditOutcome(val wire: String) { Succeeded("ok"), Failed("failed") }

internal data class ExpansionAuditRecord(
    val epochMillis: Long,
    val event: ExpansionEvent,
    val outcome: AuditOutcome,
)

internal class ExpansionAudit(
    private val journal: EncryptedRecoveryState,
    private val clock: Clock = Clock.System,
) {
    suspend fun record(event: ExpansionEvent, outcome: AuditOutcome) {
        journal.update { stored ->
            val record = ExpansionAuditRecord(clock.now().toEpochMilliseconds(), event, outcome)
            encode((decode(stored) + record).takeLast(MAX_EVENTS)) to Unit
        }
    }

    suspend fun snapshot(): List<ExpansionAuditRecord> {
        val stored = journal.read()
        return try {
            decode(stored).asReversed()
        } finally {
            stored?.fill(0)
        }
    }

    suspend fun clear() = journal.update { encode(emptyList()) to Unit }

    fun summary(records: List<ExpansionAuditRecord>): String = records.joinToString("\n") {
        "${Instant.fromEpochMilliseconds(it.epochMillis)} ${it.event.wire} ${it.outcome.wire}"
    }

    private fun encode(records: List<ExpansionAuditRecord>): ByteArray =
        records.joinToString(separator = "\n", prefix = "PVA1\n") {
            "${it.epochMillis} ${it.event.wire} ${it.outcome.wire}"
        }.encodeToByteArray()

    private fun decode(bytes: ByteArray?): List<ExpansionAuditRecord> {
        if (bytes == null) return emptyList()
        val rows = bytes.decodeToString(throwOnInvalidSequence = true).split('\n')
        require(rows.first() == "PVA1")
        return rows.drop(1).filter(String::isNotEmpty).also { require(it.size <= MAX_EVENTS) }.map { row ->
            val fields = row.split(' ')
            require(fields.size == 3)
            ExpansionAuditRecord(
                fields[0].toLong(),
                ExpansionEvent.entries.first { it.wire == fields[1] },
                AuditOutcome.entries.first { it.wire == fields[2] },
            )
        }
    }

    private companion object {
        const val MAX_EVENTS = 2048
    }
}
