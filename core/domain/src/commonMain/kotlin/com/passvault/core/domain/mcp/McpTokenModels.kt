package com.passvault.core.domain.mcp

import com.passvault.core.domain.model.SensitiveText
import kotlinx.serialization.Serializable

/** Fine-grained capability scopes enforced by the PassVault headless MCP server. */
@Serializable
enum class McpScope {
    READ_METADATA,
    USE_SECRETS,
    READ_SECRETS,
    CREATE,
    UPDATE,
    TRASH,
    PERMANENT_DELETE,
    ORGANIZE,
    GENERATE,
    HEALTH_AUDIT,
    MULTI_VAULT,
}

/** High-level permission presets surfaced in Desktop Settings dropdowns. */
@Serializable
enum class McpPermissionPreset(val scopes: Set<McpScope>) {
    BLIND_USE_ONLY(
        setOf(
            McpScope.READ_METADATA,
            McpScope.USE_SECRETS,
            McpScope.GENERATE,
            McpScope.HEALTH_AUDIT,
        ),
    ),
    READ_AND_USE(
        setOf(
            McpScope.READ_METADATA,
            McpScope.USE_SECRETS,
            McpScope.READ_SECRETS,
            McpScope.GENERATE,
            McpScope.HEALTH_AUDIT,
        ),
    ),
    READ_CREATE_EDIT(
        setOf(
            McpScope.READ_METADATA,
            McpScope.USE_SECRETS,
            McpScope.READ_SECRETS,
            McpScope.CREATE,
            McpScope.UPDATE,
            McpScope.TRASH,
            McpScope.ORGANIZE,
            McpScope.GENERATE,
            McpScope.HEALTH_AUDIT,
        ),
    ),
    FULL_CONTROL(
        setOf(
            McpScope.READ_METADATA,
            McpScope.USE_SECRETS,
            McpScope.READ_SECRETS,
            McpScope.CREATE,
            McpScope.UPDATE,
            McpScope.TRASH,
            McpScope.PERMANENT_DELETE,
            McpScope.ORGANIZE,
            McpScope.GENERATE,
            McpScope.HEALTH_AUDIT,
        ),
    ),
}

/** User-selectable token lifetimes, including non-expiring tokens (`NEVER`). */
enum class McpTokenTtl(val durationMillis: Long?) {
    FIFTEEN_MINUTES(15L * 60_000L),
    ONE_HOUR(60L * 60_000L),
    TWENTY_FOUR_HOURS(24L * 60L * 60_000L),
    SEVEN_DAYS(7L * 24L * 60L * 60_000L),
    THIRTY_DAYS(30L * 24L * 60L * 60_000L),
    NEVER(null),
}

/** Immutable capability policy cryptographically bound into the token slot's AEAD AAD. */
@Serializable
data class McpTokenPolicy(
    val preset: McpPermissionPreset,
    val scopes: Set<McpScope>,
    val vaultHandles: List<String>,
    val folderId: String? = null,
) {
    init {
        require(scopes.isNotEmpty()) { "MCP token policy must grant at least one scope" }
        require(vaultHandles.isNotEmpty()) { "MCP token policy must target at least one vault handle" }
    }

    /** Deterministic canonical serialization used inside AEAD associated data. */
    fun canonicalJson(): String {
        val sortedScopes = scopes.map { it.name }.sorted().joinToString(",") { "\"$it\"" }
        val sortedHandles = vaultHandles.distinct().sorted().joinToString(",") { "\"${escapeJson(it)}\"" }
        val folderFragment = folderId?.let { "\"${escapeJson(it)}\"" } ?: "null"
        return "{\"preset\":\"${preset.name}\",\"scopes\":[$sortedScopes]," +
            "\"vaultHandles\":[$sortedHandles],\"folderId\":$folderFragment}"
    }

    override fun toString(): String = "McpTokenPolicy([REDACTED])"

    private fun escapeJson(value: String): String = buildString(value.length) {
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }
}

/** Redacted summary of an active, expired, or locked MCP token displayed in Desktop Settings. */
data class McpTokenSummary(
    val tokenId: String,
    val name: String,
    val preset: McpPermissionPreset,
    val scopes: Set<McpScope>,
    val vaultHandles: List<String>,
    val folderId: String?,
    val createdAt: Long,
    val expiresAt: Long?,
    val lastUsedAt: Long?,
    val useCount: Long,
    val isExpired: Boolean,
    val isLocked: Boolean,
) {
    override fun toString(): String = "McpTokenSummary([REDACTED])"
}

/** One-time issued MCP token returned only at creation time; [close] wipes the bearer secret. */
class IssuedMcpToken(
    val summary: McpTokenSummary,
    val bearerToken: SensitiveText,
) : AutoCloseable {
    override fun close() {
        bearerToken.clear()
    }

    override fun toString(): String = "IssuedMcpToken([REDACTED])"
}

/** Redacted MCP audit log entry (never stores token secrets or plaintext vault values). */
@Serializable
data class McpAuditRecord(
    val timestampMillis: Long,
    val tokenId: String,
    val tool: String,
    val vaultHandle: String,
    val itemId: String? = null,
    val outcome: String,
) {
    override fun toString(): String = "McpAuditRecord([REDACTED])"
}
