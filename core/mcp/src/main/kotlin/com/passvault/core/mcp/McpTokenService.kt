package com.passvault.core.mcp

import androidx.room.immediateTransaction
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.mcp.McpTokenSlotRecord
import com.passvault.core.database.mcp.McpTokenSlotTable
import com.passvault.core.domain.mcp.IssuedMcpToken
import com.passvault.core.domain.mcp.McpAuditRecord
import com.passvault.core.domain.mcp.McpPermissionPreset
import com.passvault.core.domain.mcp.McpScope
import com.passvault.core.domain.mcp.McpTokenPolicy
import com.passvault.core.domain.mcp.McpTokenSummary
import com.passvault.core.domain.mcp.McpTokenTtl
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.time.Clock

/** Target vault slot whose VEK is wrapped into a newly issued MCP capability token. */
class VaultTokenTarget(
    val handle: String,
    val database: VaultDatabase,
    val vek: ByteArray,
) {
    override fun toString(): String = "VaultTokenTarget([REDACTED])"
}

/** Sanitized authentication/authorization errors exposed cleanly at the MCP JSON-RPC boundary. */
sealed class McpAuthException(val code: Int, val safeMessage: String) : Exception(safeMessage) {
    class InvalidFormat : McpAuthException(-32001, "Invalid MCP token format")
    class UnknownToken : McpAuthException(-32001, "MCP token not recognized or revoked")
    class InvalidToken : McpAuthException(-32001, "Invalid MCP token")
    class TokenExpired : McpAuthException(-32001, "MCP token has expired")
    class TokenLocked : McpAuthException(-32001, "MCP token locked after repeated invalid attempts")
    class RateLimited : McpAuthException(-32001, "Too many invalid MCP token attempts; retry shortly")
    class TokenRevoked : McpAuthException(-32001, "MCP token revoked or vault key rotated")
    class InsufficientScope(scope: McpScope) :
        McpAuthException(-32003, "MCP token lacks required permission: ${scope.name}")
    class VaultOutOfScope : McpAuthException(-32003, "Vault is outside this MCP token's scope")
    class FolderOutOfScope : McpAuthException(-32003, "Folder is outside this MCP token's scope")
}

/**
 * Manages issuance, listing, instant revocation, and per-call zero-idle-VEK authorization for
 * `PVM1` Token-Wrapped Revocable Capability Slots.
 */
class McpTokenService(
    private val crypto: CryptoEngine,
    private val routeIndex: McpTokenRouteIndex? = null,
    private val auditStore: McpAuditStore? = null,
    private val clock: Clock = Clock.System,
) {
    private val json = Json { ignoreUnknownKeys = false }

    suspend fun issueToken(
        name: String,
        ttl: McpTokenTtl,
        preset: McpPermissionPreset,
        targets: List<VaultTokenTarget>,
        folderId: String? = null,
        customExpiresAtMillis: Long? = null,
    ): IssuedMcpToken {
        val trimmedName = name.trim()
        require(trimmedName.isNotEmpty() && trimmedName.length <= MAX_TOKEN_NAME_LENGTH) {
            "Token name must be 1..$MAX_TOKEN_NAME_LENGTH characters"
        }
        require(targets.isNotEmpty()) { "At least one target vault is required" }
        val now = clock.now().toEpochMilliseconds()
        val expiresAt = customExpiresAtMillis ?: ttl.durationMillis?.let { now + it }
        require(expiresAt == null || expiresAt > now) { "Token expiration must be in the future" }

        val handles = targets.map { it.handle }.distinct().sorted()
        val scopes = if (handles.size > 1) preset.scopes + McpScope.MULTI_VAULT else preset.scopes
        val policy = McpTokenPolicy(preset, scopes, handles, folderId?.takeIf { it.isNotBlank() })
        val canonicalScopeJson = policy.canonicalJson()
        val tokenUuid = UUID.randomUUID()
        val tokenId = tokenUuid.toString()
        val tokenSecret = crypto.generateRandom(McpTokenCodec.SECRET_BYTES).getOrThrow()

        return try {
            for (target in targets) {
                insertCapabilitySlot(
                    target, tokenId, tokenSecret, now, expiresAt, trimmedName, policy, canonicalScopeJson,
                )
            }
            routeIndex?.register(tokenId, handles)
            auditStore?.append(
                McpAuditRecord(now, tokenId, "token.issue", handles.first(), null, "ok"),
            )
            val summary = McpTokenSummary(
                tokenId = tokenId,
                name = trimmedName,
                preset = preset,
                scopes = scopes,
                vaultHandles = handles,
                folderId = policy.folderId,
                createdAt = now,
                expiresAt = expiresAt,
                lastUsedAt = null,
                useCount = 0L,
                isExpired = false,
                isLocked = false,
            )
            IssuedMcpToken(summary, McpTokenCodec.encode(tokenUuid, tokenSecret))
        } finally {
            tokenSecret.fill(0)
        }
    }

    suspend fun listTokens(database: VaultDatabase, vek: ByteArray): List<McpTokenSummary> {
        val metadata = requireNotNull(database.vaultMetadataDao().get()) { "Vault metadata missing" }
        val now = clock.now().toEpochMilliseconds()
        val records = database.useReaderConnection { conn -> McpTokenSlotTable.listAll(conn) }
        return try {
            records.map { record ->
                val meta = McpTokenCrypto.decryptMetadata(
                    crypto, vek, metadata.vaultId, record.tokenId, record.metadataNonce, record.metadataCiphertext,
                )
                val expiresAt = record.expiresAt
                McpTokenSummary(
                    tokenId = record.tokenId,
                    name = meta.name,
                    preset = meta.policy.preset,
                    scopes = meta.policy.scopes,
                    vaultHandles = meta.policy.vaultHandles,
                    folderId = meta.policy.folderId,
                    createdAt = record.createdAt,
                    expiresAt = expiresAt,
                    lastUsedAt = record.lastUsedAt,
                    useCount = record.useCount,
                    isExpired = expiresAt != null && now >= expiresAt,
                    isLocked = record.lockedAt != null,
                )
            }
        } finally {
            records.forEach { it.clearCryptoMaterial() }
        }
    }

    suspend fun revokeToken(database: VaultDatabase, tokenId: String, vaultHandle: String): Boolean =
        revokeTokenAcrossVaults(listOf(vaultHandle to database), tokenId)

    /** Revokes [tokenId] across all supplied vault databases and removes its route index entry. */
    suspend fun revokeTokenAcrossVaults(
        targets: List<Pair<String, VaultDatabase>>,
        tokenId: String,
    ): Boolean {
        var removedAny = false
        for ((handle, database) in targets) {
            val removed = database.useWriterConnection { conn ->
                conn.immediateTransaction { McpTokenSlotTable.revoke(this, tokenId) }
            }
            if (removed) {
                removedAny = true
                auditStore?.append(
                    McpAuditRecord(clock.now().toEpochMilliseconds(), tokenId, "token.revoke", handle, null, "ok"),
                )
            }
        }
        if (removedAny) routeIndex?.remove(tokenId)
        return removedAny
    }

    suspend fun revokeAllTokens(database: VaultDatabase, vaultHandle: String) {
        val ids = database.useReaderConnection { conn -> McpTokenSlotTable.listAll(conn) }
            .also { list -> list.forEach { it.clearCryptoMaterial() } }
            .map { it.tokenId }
        database.useWriterConnection { conn ->
            conn.immediateTransaction { McpTokenSlotTable.clear(this) }
        }
        ids.forEach { id -> routeIndex?.remove(id) }
        routeIndex?.removeVaultHandle(vaultHandle)
        auditStore?.append(
            McpAuditRecord(clock.now().toEpochMilliseconds(), "all", "token.revoke_all", vaultHandle, null, "ok"),
        )
    }

    /**
     * Authorizes a single MCP operation by re-validating the SQLite slot, verifying the bearer
     * secret in constant time, checking TTL/lockout/scope/generation, unwrapping an ephemeral VEK,
     * executing [block], and zeroizing the VEK immediately in `finally`.
     */
    @Suppress("LongParameterList")
    suspend fun <T> withAuthorizedVek(
        tokenChars: CharArray,
        database: VaultDatabase,
        vaultHandle: String,
        requiredScope: McpScope? = null,
        requiredAnyScopes: Set<McpScope> = emptySet(),
        requestedFolderId: String? = null,
        block: suspend (vek: ByteArray, policy: McpTokenPolicy, tokenId: String) -> T,
    ): T {
        val parsed = McpTokenCodec.parse(tokenChars) ?: failAuth(McpAuthException.InvalidFormat())
        return parsed.use { token ->
            val metadata = database.vaultMetadataDao().get() ?: failAuth(McpAuthException.UnknownToken())
            val now = clock.now().toEpochMilliseconds()
            val record = database.useReaderConnection { conn ->
                McpTokenSlotTable.findById(conn, token.tokenId)
            } ?: failAuth(McpAuthException.UnknownToken())
            try {
                validateSlotBeforeUnwrap(record, token, metadata.vaultId, database, now)
                val policy = parseAndValidatePolicy(
                    record, vaultHandle, requiredScope, requiredAnyScopes, requestedFolderId,
                )
                val vek = unwrapVerifiedVek(record, token.secret, metadata)
                try {
                    val recorded = database.useWriterConnection { conn ->
                        conn.immediateTransaction {
                            McpTokenSlotTable.recordUsage(this, token.tokenId, now)
                        }
                    }
                    if (!recorded) failAuth(McpAuthException.TokenLocked())
                    block(vek, policy, token.tokenId)
                } finally {
                    vek.fill(0)
                }
            } finally {
                record.clearCryptoMaterial()
            }
        }
    }

    @Suppress("LongParameterList")
    private suspend fun insertCapabilitySlot(
        target: VaultTokenTarget,
        tokenId: String,
        tokenSecret: ByteArray,
        createdAt: Long,
        expiresAt: Long?,
        name: String,
        policy: McpTokenPolicy,
        canonicalScopeJson: String,
    ) {
        val metadata = requireNotNull(target.database.vaultMetadataDao().get()) { "Vault metadata missing" }
        val vekGeneration = McpTokenSlotTable.verifyVaultGeneration(metadata, crypto, target.vek)
        val verifier = McpTokenCrypto.verifierHash(crypto, tokenSecret, metadata.vaultId, tokenId)
        val wrapped = McpTokenCrypto.wrapVek(
            crypto = crypto,
            vek = target.vek,
            tokenSecret = tokenSecret,
            vaultId = metadata.vaultId,
            tokenId = tokenId,
            vekGeneration = vekGeneration,
            createdAt = createdAt,
            expiresAt = expiresAt,
            canonicalScopeJson = canonicalScopeJson,
        )
        val encryptedMeta = McpTokenCrypto.encryptMetadata(
            crypto = crypto,
            vek = target.vek,
            vaultId = metadata.vaultId,
            tokenId = tokenId,
            metadata = EncryptedMcpTokenMetadata(name, policy),
        )
        val record = McpTokenSlotRecord(
            tokenId = tokenId,
            verifierHash = verifier,
            wrappedVek = CryptoEnvelope.encode(wrapped),
            vekNonce = wrapped.nonce.copyOf(),
            vekGeneration = vekGeneration,
            createdAt = createdAt,
            expiresAt = expiresAt,
            scopeJson = canonicalScopeJson,
            metadataNonce = encryptedMeta.nonce.copyOf(),
            metadataCiphertext = CryptoEnvelope.encode(encryptedMeta),
            lastUsedAt = null,
            useCount = 0L,
            failedAttempts = 0,
            nextAllowedAt = 0L,
            lockedAt = null,
        )
        try {
            target.database.useWriterConnection { conn ->
                conn.immediateTransaction { McpTokenSlotTable.insert(this, record) }
            }
        } finally {
            wrapped.clear()
            encryptedMeta.clear()
            record.clearCryptoMaterial()
        }
    }

    private suspend fun validateSlotBeforeUnwrap(
        record: McpTokenSlotRecord,
        token: ParsedMcpToken,
        vaultId: String,
        database: VaultDatabase,
        now: Long,
    ) {
        if (record.lockedAt != null) failAuth(McpAuthException.TokenLocked())
        if (now < record.nextAllowedAt) failAuth(McpAuthException.RateLimited())
        val expectedVerifier = McpTokenCrypto.verifierHash(crypto, token.secret, vaultId, token.tokenId)
        val matched = try {
            crypto.constantTimeEquals(expectedVerifier, record.verifierHash)
        } finally {
            expectedVerifier.fill(0)
        }
        if (!matched) {
            val state = database.useWriterConnection { conn ->
                conn.immediateTransaction {
                    McpTokenSlotTable.recordFailedAttempt(this, token.tokenId, now)
                }
            }
            if (state?.lockedAt != null) failAuth(McpAuthException.TokenLocked())
            failAuth(McpAuthException.InvalidToken())
        }
        val expiresAt = record.expiresAt
        if (expiresAt != null && now >= expiresAt) {
            failAuth(McpAuthException.TokenExpired())
        }
    }

    private fun parseAndValidatePolicy(
        record: McpTokenSlotRecord,
        vaultHandle: String,
        requiredScope: McpScope?,
        requiredAnyScopes: Set<McpScope>,
        requestedFolderId: String?,
    ): McpTokenPolicy {
        val policy = try {
            json.decodeFromString(McpTokenPolicy.serializer(), record.scopeJson)
        } catch (_: SerializationException) {
            failAuth(McpAuthException.TokenRevoked())
        } catch (_: IllegalArgumentException) {
            failAuth(McpAuthException.TokenRevoked())
        }
        if (policy.canonicalJson() != record.scopeJson) failAuth(McpAuthException.TokenRevoked())
        if (vaultHandle !in policy.vaultHandles) failAuth(McpAuthException.VaultOutOfScope())
        enforceRequiredScopes(policy, requiredScope, requiredAnyScopes)
        if (policy.folderId != null && requestedFolderId != null && requestedFolderId != policy.folderId) {
            failAuth(McpAuthException.FolderOutOfScope())
        }
        return policy
    }

    private fun enforceRequiredScopes(
        policy: McpTokenPolicy,
        requiredScope: McpScope?,
        requiredAnyScopes: Set<McpScope>,
    ) {
        if (requiredScope != null && requiredScope !in policy.scopes) {
            failAuth(McpAuthException.InsufficientScope(requiredScope))
        }
        if (requiredAnyScopes.isNotEmpty() && policy.scopes.none { it in requiredAnyScopes }) {
            failAuth(McpAuthException.InsufficientScope(requiredAnyScopes.first()))
        }
    }

    @Suppress("TooGenericExceptionCaught") // Any AEAD or verification mismatch fails closed as revoked/tampered.
    private suspend fun unwrapVerifiedVek(
        record: McpTokenSlotRecord,
        tokenSecret: ByteArray,
        metadata: com.passvault.core.database.entity.VaultMetadataEntity,
    ): ByteArray {
        val vek = try {
            McpTokenCrypto.unwrapVek(
                crypto = crypto,
                wrappedVek = record.wrappedVek,
                vekNonce = record.vekNonce,
                tokenSecret = tokenSecret,
                vaultId = metadata.vaultId,
                tokenId = record.tokenId,
                vekGeneration = record.vekGeneration,
                createdAt = record.createdAt,
                expiresAt = record.expiresAt,
                canonicalScopeJson = record.scopeJson,
            )
        } catch (_: Exception) {
            failAuth(McpAuthException.TokenRevoked())
        }
        val currentGeneration = try {
            McpTokenSlotTable.verifyVaultGeneration(metadata, crypto, vek)
        } catch (_: Exception) {
            vek.fill(0)
            failAuth(McpAuthException.TokenRevoked())
        }
        if (currentGeneration != record.vekGeneration) {
            vek.fill(0)
            failAuth(McpAuthException.TokenRevoked())
        }
        return vek
    }

    private fun failAuth(error: McpAuthException): Nothing = throw error

    private companion object {
        const val MAX_TOKEN_NAME_LENGTH = 80
    }
}
