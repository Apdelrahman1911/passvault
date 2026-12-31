package com.passvault.core.database.mcp

import androidx.room.PooledConnection
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.database.entity.VaultMetadataEntity

/**
 * Persisted row inside a vault's SQLite database representing one revocable `PVM1` MCP capability slot.
 *
 * The immutable policy columns (`vekGeneration`, `createdAt`, `expiresAt`, `scopeJson`) are bound
 * into `wrappedVek`'s AEAD associated data so local SQLite tampering cannot extend TTLs or escalate scopes.
 */
class McpTokenSlotRecord(
    val tokenId: String,
    val verifierHash: ByteArray,
    val wrappedVek: ByteArray,
    val vekNonce: ByteArray,
    val vekGeneration: Long,
    val createdAt: Long,
    val expiresAt: Long?,
    val scopeJson: String,
    val metadataNonce: ByteArray,
    val metadataCiphertext: ByteArray,
    val lastUsedAt: Long?,
    val useCount: Long,
    val failedAttempts: Int,
    val nextAllowedAt: Long,
    val lockedAt: Long?,
) {
    fun clearCryptoMaterial() {
        verifierHash.fill(0)
        wrappedVek.fill(0)
        vekNonce.fill(0)
        metadataNonce.fill(0)
        metadataCiphertext.fill(0)
    }

    override fun toString(): String = "McpTokenSlotRecord([REDACTED])"
}

/** Result of recording a failed MCP token authentication attempt. */
data class McpAuthFailureState(
    val failedAttempts: Int,
    val nextAllowedAt: Long,
    val lockedAt: Long?,
)

/**
 * Unmanaged SQLite table `mcp_token_slots` living directly inside each vault's `vault.db`.
 *
 * Storing capability slots inside `vault.db` makes master-key rotation (`rotateMasterKeyAndPassword`),
 * compromise rotation (`rotateCompromisedSlots`), and backup restore (`VaultBackupService` /
 * `VaultBackupV2Service`) atomically invalidate every MCP token inside the exact same Room
 * `immediateTransaction`, and gives running headless MCP processes instant revocation visibility.
 */
object McpTokenSlotTable {
    const val MAX_FAILED_ATTEMPTS_BEFORE_LOCK = 20
    private const val PROGRESSIVE_DELAY_THRESHOLD = 3
    private const val PROGRESSIVE_DELAY_STEP_MS = 500L
    private const val MAX_PROGRESSIVE_DELAY_MS = 5_000L
    private const val GENERATION_MAGIC = 0x505656454b47454eL
    private const val VERIFICATION_AAD = "verification"

    suspend fun ensureTable(connection: PooledConnection) {
        connection.usePrepared(
            """CREATE TABLE IF NOT EXISTS mcp_token_slots (
                token_id TEXT PRIMARY KEY NOT NULL,
                verifier_hash BLOB NOT NULL,
                wrapped_vek BLOB NOT NULL,
                vek_nonce BLOB NOT NULL,
                vek_generation INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                expires_at INTEGER,
                scope_json TEXT NOT NULL,
                metadata_nonce BLOB NOT NULL,
                metadata_ciphertext BLOB NOT NULL,
                last_used_at INTEGER,
                use_count INTEGER NOT NULL DEFAULT 0,
                failed_attempts INTEGER NOT NULL DEFAULT 0,
                next_allowed_at INTEGER NOT NULL DEFAULT 0,
                locked_at INTEGER
            )""",
        ) { it.step() }
    }

    private suspend fun tableExists(connection: PooledConnection): Boolean =
        connection.usePrepared(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'mcp_token_slots'",
        ) { it.step() }

    suspend fun insert(connection: PooledConnection, record: McpTokenSlotRecord) {
        ensureTable(connection)
        connection.usePrepared(
            """INSERT INTO mcp_token_slots (
                token_id, verifier_hash, wrapped_vek, vek_nonce, vek_generation,
                created_at, expires_at, scope_json, metadata_nonce, metadata_ciphertext,
                last_used_at, use_count, failed_attempts, next_allowed_at, locked_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        ) { stmt ->
            stmt.bindText(1, record.tokenId)
            stmt.bindBlob(2, record.verifierHash)
            stmt.bindBlob(3, record.wrappedVek)
            stmt.bindBlob(4, record.vekNonce)
            stmt.bindLong(5, record.vekGeneration)
            stmt.bindLong(6, record.createdAt)
            if (record.expiresAt == null) stmt.bindNull(7) else stmt.bindLong(7, record.expiresAt)
            stmt.bindText(8, record.scopeJson)
            stmt.bindBlob(9, record.metadataNonce)
            stmt.bindBlob(10, record.metadataCiphertext)
            if (record.lastUsedAt == null) stmt.bindNull(11) else stmt.bindLong(11, record.lastUsedAt)
            stmt.bindLong(12, record.useCount)
            stmt.bindLong(13, record.failedAttempts.toLong())
            stmt.bindLong(14, record.nextAllowedAt)
            if (record.lockedAt == null) stmt.bindNull(15) else stmt.bindLong(15, record.lockedAt)
            stmt.step()
        }
    }

    suspend fun findById(connection: PooledConnection, tokenId: String): McpTokenSlotRecord? {
        if (!tableExists(connection)) return null
        var result: McpTokenSlotRecord? = null
        connection.usePrepared(
            """SELECT token_id, verifier_hash, wrapped_vek, vek_nonce, vek_generation,
                      created_at, expires_at, scope_json, metadata_nonce, metadata_ciphertext,
                      last_used_at, use_count, failed_attempts, next_allowed_at, locked_at
               FROM mcp_token_slots WHERE token_id = ?""",
        ) { stmt ->
            stmt.bindText(1, tokenId)
            if (stmt.step()) {
                result = readRecord(stmt)
            }
        }
        return result
    }

    suspend fun listAll(connection: PooledConnection): List<McpTokenSlotRecord> {
        if (!tableExists(connection)) return emptyList()
        return connection.usePrepared(
            """SELECT token_id, verifier_hash, wrapped_vek, vek_nonce, vek_generation,
                      created_at, expires_at, scope_json, metadata_nonce, metadata_ciphertext,
                      last_used_at, use_count, failed_attempts, next_allowed_at, locked_at
               FROM mcp_token_slots ORDER BY created_at DESC""",
        ) { stmt ->
            buildList {
                while (stmt.step()) add(readRecord(stmt))
            }
        }
    }

    /** Records a successful use only if the slot is not locked; returns false if locked/removed. */
    suspend fun recordUsage(connection: PooledConnection, tokenId: String, usedAt: Long): Boolean {
        if (!tableExists(connection)) return false
        connection.usePrepared(
            """UPDATE mcp_token_slots
               SET last_used_at = ?, use_count = use_count + 1, failed_attempts = 0, next_allowed_at = 0
               WHERE token_id = ? AND locked_at IS NULL""",
        ) { stmt ->
            stmt.bindLong(1, usedAt)
            stmt.bindText(2, tokenId)
            stmt.step()
        }
        return connection.usePrepared("SELECT changes()") { stmt ->
            stmt.step() && stmt.getLong(0) > 0L
        }
    }

    suspend fun recordFailedAttempt(
        connection: PooledConnection,
        tokenId: String,
        nowMillis: Long,
    ): McpAuthFailureState? {
        val current = findById(connection, tokenId) ?: return null
        val nextAttempts = current.failedAttempts + 1
        current.clearCryptoMaterial()
        val delayMs = if (nextAttempts >= PROGRESSIVE_DELAY_THRESHOLD) {
            ((nextAttempts - 2) * PROGRESSIVE_DELAY_STEP_MS).coerceIn(0L, MAX_PROGRESSIVE_DELAY_MS)
        } else {
            0L
        }
        val nextAllowed = nowMillis + delayMs
        val lockedAt = current.lockedAt ?: if (nextAttempts >= MAX_FAILED_ATTEMPTS_BEFORE_LOCK) nowMillis else null
        connection.usePrepared(
            """UPDATE mcp_token_slots
               SET failed_attempts = ?, next_allowed_at = ?, locked_at = ?
               WHERE token_id = ?""",
        ) { stmt ->
            stmt.bindLong(1, nextAttempts.toLong())
            stmt.bindLong(2, nextAllowed)
            if (lockedAt == null) stmt.bindNull(3) else stmt.bindLong(3, lockedAt)
            stmt.bindText(4, tokenId)
            stmt.step()
        }
        return McpAuthFailureState(nextAttempts, nextAllowed, lockedAt)
    }

    suspend fun revoke(connection: PooledConnection, tokenId: String): Boolean {
        val existed = tableExists(connection) &&
            findById(connection, tokenId)?.also { it.clearCryptoMaterial() } != null
        if (existed) {
            connection.usePrepared("DELETE FROM mcp_token_slots WHERE token_id = ?") { stmt ->
                stmt.bindText(1, tokenId)
                stmt.step()
            }
        }
        return existed
    }

    suspend fun clear(connection: PooledConnection) {
        if (!tableExists(connection)) return
        connection.usePrepared("DELETE FROM mcp_token_slots") { it.step() }
    }

    /**
     * Verifies [vek] against [metadata]'s encrypted verification record and returns the vault's
     * monotonic VEK rotation generation (`0` before the first master-key rotation).
     */
    suspend fun verifyVaultGeneration(
        metadata: VaultMetadataEntity,
        crypto: CryptoEngine,
        vek: ByteArray,
    ): Long {
        val normalized = CryptoEnvelope.normalize(metadata.encryptedVerificationRecord)
        val decrypted = try {
            crypto.decrypt(
                ciphertext = normalized,
                nonce = metadata.verificationNonce,
                key = vek,
                associatedData = VERIFICATION_AAD.encodeToByteArray(),
            ).getOrThrow()
        } finally {
            normalized.fill(0)
        }
        return try {
            require(decrypted.size == 32) { "Invalid vault verification record length" }
            if (readBigEndianLong(decrypted, 0) == GENERATION_MAGIC) {
                val generation = readBigEndianLong(decrypted, 8)
                require(generation > 0L) { "Invalid vault generation counter" }
                generation
            } else {
                0L
            }
        } finally {
            decrypted.fill(0)
        }
    }

    private fun readBigEndianLong(bytes: ByteArray, offset: Int): Long {
        var result = 0L
        for (index in 0 until 8) {
            result = (result shl 8) or (bytes[offset + index].toLong() and 0xffL)
        }
        return result
    }

    private fun readRecord(stmt: androidx.sqlite.SQLiteStatement): McpTokenSlotRecord = McpTokenSlotRecord(
        tokenId = stmt.getText(0),
        verifierHash = stmt.getBlob(1),
        wrappedVek = stmt.getBlob(2),
        vekNonce = stmt.getBlob(3),
        vekGeneration = stmt.getLong(4),
        createdAt = stmt.getLong(5),
        expiresAt = if (stmt.isNull(6)) null else stmt.getLong(6),
        scopeJson = stmt.getText(7),
        metadataNonce = stmt.getBlob(8),
        metadataCiphertext = stmt.getBlob(9),
        lastUsedAt = if (stmt.isNull(10)) null else stmt.getLong(10),
        useCount = stmt.getLong(11),
        failedAttempts = stmt.getLong(12).toInt(),
        nextAllowedAt = stmt.getLong(13),
        lockedAt = if (stmt.isNull(14)) null else stmt.getLong(14),
    )
}
