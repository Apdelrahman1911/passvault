package com.passvault.desktop

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.mcp.IssuedMcpToken
import com.passvault.core.domain.mcp.McpPermissionPreset
import com.passvault.core.domain.mcp.McpTokenTtl
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.FolderRepository
import com.passvault.core.mcp.HeadlessVaultRuntime
import com.passvault.core.mcp.McpClientConfigGenerator
import com.passvault.core.mcp.McpClientPreset
import com.passvault.core.mcp.VaultTokenTarget
import com.passvault.core.security.ClipboardService
import com.passvault.feature.settings.ui.McpAccessActions
import com.passvault.feature.settings.ui.McpAccessState
import com.passvault.feature.settings.ui.McpAuditDisplay
import com.passvault.feature.settings.ui.McpClientOption
import com.passvault.feature.settings.ui.McpFolderOption
import com.passvault.feature.settings.ui.McpTokenDisplay
import com.passvault.shared.di.activeVaultHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.Koin

/**
 * Desktop controller wiring the `AI & MCP Access` Settings screen to `:core:mcp`'s
 * `McpTokenService`, `McpAuditStore`, and `McpClientConfigGenerator`.
 */
internal class DesktopMcpAccessController(
    private val rootKoinProvider: () -> Koin,
    private val activeGraphProvider: () -> Koin?,
    private val clipboardProvider: () -> ClipboardService,
    private val scope: CoroutineScope,
    private val runtime: HeadlessVaultRuntime = HeadlessVaultRuntime(crypto = DesktopCryptoEngine()),
) : McpAccessActions {
    private val executablePath = McpClientConfigGenerator.resolveExecutablePath()
    private val clientOptions = McpClientPreset.entries.map { preset ->
        McpClientOption(
            id = preset.name,
            label = preset.displayName,
            hint = preset.configLocationHint,
            snippet = McpClientConfigGenerator.generateSnippet(preset, executablePath),
        )
    }

    private val _state = MutableStateFlow(
        McpAccessState(executablePath = executablePath, clientOptions = clientOptions),
    )
    val state: StateFlow<McpAccessState> = _state.asStateFlow()

    override suspend fun issueToken(
        name: String,
        ttl: McpTokenTtl,
        preset: McpPermissionPreset,
        folderId: String?,
        masterPassword: SensitiveText,
    ): Result<IssuedMcpToken> = runCatching {
        try {
            val graph = requireNotNull(activeGraphProvider()) { "Vault is locked" }
            val session = graph.get<VaultSessionManager>()
            val database = graph.get<VaultDatabase>()
            val handle = rootKoinProvider().activeVaultHandle()
            require(session.matchesMasterPassword(masterPassword)) { "Incorrect master password" }
            _state.update { it.copy(isBusy = true, errorMessage = null) }
            try {
                val issued = session.withUnlockedSession { vek ->
                    runtime.tokenService.issueToken(
                        name = name,
                        ttl = ttl,
                        preset = preset,
                        targets = listOf(VaultTokenTarget(handle, database, vek)),
                        folderId = folderId,
                    )
                }
                loadSnapshot()
                issued
            } finally {
                _state.update { it.copy(isBusy = false) }
            }
        } finally {
            masterPassword.clear()
        }
    }

    override suspend fun revokeToken(tokenId: String): Result<Unit> = runCatching {
        val graph = requireNotNull(activeGraphProvider()) { "Vault is locked" }
        val database = graph.get<VaultDatabase>()
        val handle = graph.getOrNull<ActiveVaultSlot>()?.handle ?: LEGACY_VAULT_HANDLE
        _state.update { it.copy(isBusy = true, errorMessage = null) }
        try {
            runtime.tokenService.revokeToken(database, tokenId, handle)
            loadSnapshot()
        } finally {
            _state.update { it.copy(isBusy = false) }
        }
    }

    override suspend fun revokeAllTokens(): Result<Unit> = runCatching {
        val graph = requireNotNull(activeGraphProvider()) { "Vault is locked" }
        val database = graph.get<VaultDatabase>()
        val handle = graph.getOrNull<ActiveVaultSlot>()?.handle ?: LEGACY_VAULT_HANDLE
        _state.update { it.copy(isBusy = true, errorMessage = null) }
        try {
            runtime.tokenService.revokeAllTokens(database, handle)
            loadSnapshot()
        } finally {
            _state.update { it.copy(isBusy = false) }
        }
    }

    override suspend fun copySensitiveToken(token: SensitiveText): Boolean = runCatching {
        val raw = token.toStringUnsafe()
        clipboardProvider().copySensitive(raw)
        true
    }.getOrDefault(false)

    override fun copyPlainText(text: String) {
        scope.launch { runCatching { clipboardProvider().copy(text) } }
    }

    override fun refresh() {
        scope.launch { loadSnapshot() }
    }

    @Suppress("TooGenericExceptionCaught") // Keep Settings UI resilient if vault locks mid-refresh.
    suspend fun loadSnapshot() = withContext(Dispatchers.IO) {
        val graph = activeGraphProvider() ?: return@withContext
        try {
            val database = graph.get<VaultDatabase>()
            val session = graph.get<VaultSessionManager>()
            val folderRepo = graph.get<FolderRepository>()
            val handle = graph.getOrNull<ActiveVaultSlot>()?.handle ?: LEGACY_VAULT_HANDLE
            val folders = folderRepo.getAll().getOrDefault(emptyList())
            val folderNames = folders.associate { it.id.value to it.name }
            val summaries = session.withUnlockedSession { vek ->
                runtime.tokenService.listTokens(database, vek)
            }
            val audit = runCatching { runtime.auditStore.recent(limit = 10) }.getOrDefault(emptyList())
            _state.value = McpAccessState(
                tokens = summaries.map { summary ->
                    McpTokenDisplay(
                        tokenId = summary.tokenId,
                        name = summary.name,
                        preset = summary.preset,
                        vaultHandles = summary.vaultHandles,
                        folderLabel = summary.folderId?.let { folderNames[it] ?: it },
                        createdAt = summary.createdAt,
                        expiresAt = summary.expiresAt,
                        lastUsedAt = summary.lastUsedAt,
                        useCount = summary.useCount,
                        isExpired = summary.isExpired,
                        isLocked = summary.isLocked,
                    )
                },
                auditRecords = audit.map { record ->
                    McpAuditDisplay(record.timestampMillis, record.tool, record.outcome, record.itemId)
                },
                folders = folders.map { McpFolderOption(it.id.value, it.name) },
                activeVaultHandle = handle,
                executablePath = executablePath,
                clientOptions = clientOptions,
            )
        } catch (_: Exception) {
            // Vault may have locked while refreshing; keep UI safe.
        }
    }
}
