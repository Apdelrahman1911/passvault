package com.passvault.core.security.productivity

import java.io.InputStream
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Per-vault storage port. runExclusive must serialize publishers as well as pruning. */
interface EncryptedBackupStore {
    suspend fun runExclusive(block: suspend () -> Unit)
    suspend fun verifiedVersions(): List<VerifiedSnapshot>
    suspend fun writeEncryptedStaging(): StagedBackup
    suspend fun openStaging(version: StagedBackup): InputStream
    suspend fun authenticateAndValidate(version: StagedBackup)
    suspend fun publish(version: StagedBackup, now: Long)
    suspend fun discardStaging(version: StagedBackup)
    suspend fun removeVerified(id: String)
}

class StagedBackup(val id: String, val expectedSha256: ByteArray)

class ScheduledEncryptedBackup(
    private val planner: ScheduledBackupPlanner,
    private val store: EncryptedBackupStore,
) {
    suspend fun runIfDue(now: Long, intervalDays: Int, optedIn: Boolean = false) {
        if (!optedIn) return
        store.runExclusive {
            val last = store.verifiedVersions().maxOfOrNull { it.created }
            if (planner.due(now, last, intervalDays)) {
                val staging = store.writeEncryptedStaging()
                try {
                    store.openStaging(staging).use { check(planner.verifyChecksum(it, staging.expectedSha256)) }
                    store.authenticateAndValidate(staging)
                    store.publish(staging, now)
                } finally {
                    withContext(NonCancellable) { store.discardStaging(staging) }
                }
                planner.prune(store.verifiedVersions(), now).forEach { store.removeVerified(it) }
            }
        }
    }
}
