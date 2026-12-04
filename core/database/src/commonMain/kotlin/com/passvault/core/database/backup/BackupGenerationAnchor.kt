package com.passvault.core.database.backup

import androidx.room.PooledConnection
import androidx.room.immediateTransaction
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import com.passvault.core.database.VaultDatabase

/** Local high-water mark excluded from portable archives and preserved by in-place restore. */
internal class BackupGenerationAnchor(private val database: VaultDatabase) {
    suspend fun latest(vaultId: String): Long? = database.useReaderConnection { reader ->
        val exists = reader.usePrepared(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'backup_generation_anchor'",
        ) { it.step() }
        if (!exists) null else reader.usePrepared(
            "SELECT generation FROM backup_generation_anchor WHERE vault_id = ?",
        ) {
            it.bindText(1, vaultId)
            if (it.step()) it.getLong(0) else null
        }
    }

    suspend fun advance(vaultId: String, generation: Long? = null): Long =
        database.useWriterConnection { writer ->
            writer.immediateTransaction {
                usePrepared(
                    """CREATE TABLE IF NOT EXISTS backup_generation_anchor (
                       vault_id TEXT NOT NULL PRIMARY KEY, generation INTEGER NOT NULL
                    )""",
                ) { it.step() }
                val prior = readGeneration(vaultId)
                val next = if (generation == null) {
                    check(prior < Long.MAX_VALUE)
                    prior + 1
                } else {
                    maxOf(generation, prior)
                }
                usePrepared("INSERT OR REPLACE INTO backup_generation_anchor VALUES (?, ?)") {
                    it.bindText(1, vaultId)
                    it.bindLong(2, next)
                    it.step()
                }
                next
            }
        }

    private suspend fun PooledConnection.readGeneration(vaultId: String): Long =
        usePrepared("SELECT generation FROM backup_generation_anchor WHERE vault_id = ?") {
            it.bindText(1, vaultId)
            if (it.step()) it.getLong(0) else 0L
        }
}
