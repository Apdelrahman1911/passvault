package com.passvault.core.database.item

import androidx.room.PooledConnection
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope

/**
 * Unmanaged SQLite table that stores the encrypted sync checkpoint inside the exact same
 * Room transaction as vault item sync updates, preventing checkpoint/database divergence on crash.
 */
internal object SyncCheckpointTable {
    private const val SUBKEY_CONTEXT = "sync-checkpoint:v1"
    private const val AAD_TEXT = "passvault:sync-checkpoint:v1"
    private const val MAX_CHECKPOINT_BYTES = 8 * 1024 * 1024

    private suspend fun ensureTable(connection: PooledConnection) {
        connection.usePrepared(
            """CREATE TABLE IF NOT EXISTS sync_checkpoint_state (
                slot INTEGER PRIMARY KEY CHECK (slot = 1),
                nonce BLOB NOT NULL,
                payload BLOB NOT NULL
            )""",
        ) { it.step() }
    }

    private suspend fun tableExists(connection: PooledConnection): Boolean =
        connection.usePrepared(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'sync_checkpoint_state'",
        ) { it.step() }

    suspend fun read(
        connection: PooledConnection,
        crypto: CryptoEngine,
        vek: ByteArray,
    ): ByteArray? {
        val row = if (tableExists(connection)) readRow(connection) else null
        return row?.let { (storedNonce, storedPayload) ->
            val key = crypto.deriveSubkey(vek, SUBKEY_CONTEXT, 32).getOrThrow()
            val normalized = CryptoEnvelope.normalize(storedPayload)
            try {
                crypto.decrypt(normalized, storedNonce, key, AAD_TEXT.encodeToByteArray()).getOrThrow()
            } finally {
                key.fill(0)
                normalized.fill(0)
            }
        }
    }

    private suspend fun readRow(connection: PooledConnection): Pair<ByteArray, ByteArray>? {
        var result: Pair<ByteArray, ByteArray>? = null
        connection.usePrepared("SELECT nonce, payload FROM sync_checkpoint_state WHERE slot = 1") { stmt ->
            if (stmt.step()) {
                result = stmt.getBlob(0) to stmt.getBlob(1)
            }
        }
        return result
    }

    suspend fun write(
        connection: PooledConnection,
        crypto: CryptoEngine,
        vek: ByteArray,
        plaintext: ByteArray,
    ) {
        require(plaintext.size <= MAX_CHECKPOINT_BYTES) { "Sync checkpoint exceeds size limit" }
        ensureTable(connection)
        val key = crypto.deriveSubkey(vek, SUBKEY_CONTEXT, 32).getOrThrow()
        val encrypted = try {
            crypto.encrypt(plaintext, key, AAD_TEXT.encodeToByteArray()).getOrThrow()
        } finally {
            key.fill(0)
        }
        try {
            val encoded = CryptoEnvelope.encode(encrypted)
            connection.usePrepared(
                "INSERT OR REPLACE INTO sync_checkpoint_state(slot, nonce, payload) VALUES (1, ?, ?)",
            ) { stmt ->
                stmt.bindBlob(1, encrypted.nonce)
                stmt.bindBlob(2, encoded)
                stmt.step()
            }
        } finally {
            encrypted.clear()
        }
    }

    suspend fun clear(connection: PooledConnection) {
        if (!tableExists(connection)) return
        connection.usePrepared("DELETE FROM sync_checkpoint_state") { it.step() }
    }

    suspend fun rekey(
        connection: PooledConnection,
        crypto: CryptoEngine,
        oldVek: ByteArray,
        newVek: ByteArray,
    ) {
        val plaintext = read(connection, crypto, oldVek) ?: return
        try {
            write(connection, crypto, newVek, plaintext)
        } finally {
            plaintext.fill(0)
        }
    }
}
