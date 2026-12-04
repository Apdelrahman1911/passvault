package com.passvault.feature.backup.presentation

import kotlin.time.Instant

/** A generation is comparable only within the same vault lineage. */
data class BackupGeneration(val lineageId: String, val value: Long) {
    override fun toString() = "BackupGeneration([REDACTED])"
}

/** Populate archive fields only from authenticated inspection and the local anchor from trusted storage. */
data class BackupRestoreFreshness(
    val authenticatedTimestamp: Instant? = null,
    val authenticatedGeneration: BackupGeneration? = null,
    val currentGeneration: BackupGeneration? = null,
) {
    val status: Status get() {
        val backup = authenticatedGeneration ?: return Status.UNKNOWN
        val current = currentGeneration ?: return Status.UNKNOWN
        return when {
            backup.lineageId != current.lineageId -> Status.UNKNOWN
            backup.value < current.value -> Status.OLDER
            else -> Status.CURRENT_OR_NEWER
        }
    }

    enum class Status { UNKNOWN, OLDER, CURRENT_OR_NEWER }
}
