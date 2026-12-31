package com.passvault.feature.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.EditorialBadge
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.EditorialRowDivider
import com.passvault.core.designsystem.components.EditorialSectionLabel
import com.passvault.core.designsystem.components.PassVaultAdaptiveSheetDialog
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.mcp.IssuedMcpToken
import com.passvault.core.domain.mcp.McpPermissionPreset
import com.passvault.core.domain.mcp.McpTokenTtl
import com.passvault.core.domain.model.SensitiveText
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

data class McpClientOption(
    val id: String,
    val label: String,
    val hint: String,
    val snippet: String,
)

data class McpFolderOption(
    val id: String?,
    val label: String,
)

data class McpTokenDisplay(
    val tokenId: String,
    val name: String,
    val preset: McpPermissionPreset,
    val vaultHandles: List<String>,
    val folderLabel: String?,
    val createdAt: Long,
    val expiresAt: Long?,
    val lastUsedAt: Long?,
    val useCount: Long,
    val isExpired: Boolean,
    val isLocked: Boolean,
) {
    override fun toString(): String = "McpTokenDisplay([REDACTED])"
}

data class McpAuditDisplay(
    val timestampMillis: Long,
    val tool: String,
    val outcome: String,
    val itemId: String?,
)

data class McpAccessState(
    val tokens: List<McpTokenDisplay> = emptyList(),
    val auditRecords: List<McpAuditDisplay> = emptyList(),
    val folders: List<McpFolderOption> = emptyList(),
    val activeVaultHandle: String = "legacy",
    val executablePath: String = "",
    val clientOptions: List<McpClientOption> = emptyList(),
    val isBusy: Boolean = false,
    val errorMessage: String? = null,
)

interface McpAccessActions {
    suspend fun issueToken(
        name: String,
        ttl: McpTokenTtl,
        preset: McpPermissionPreset,
        folderId: String?,
        masterPassword: SensitiveText,
    ): Result<IssuedMcpToken>

    suspend fun revokeToken(tokenId: String): Result<Unit>
    suspend fun revokeAllTokens(): Result<Unit>
    suspend fun copySensitiveToken(token: SensitiveText): Boolean
    fun copyPlainText(text: String)
    fun refresh()
}

@Composable
fun McpAccessScreen(
    state: McpAccessState,
    actions: McpAccessActions?,
) {
    val scope = rememberCoroutineScope()
    var tokenName by remember { mutableStateOf("") }
    var selectedTtl by remember { mutableStateOf(McpTokenTtl.TWENTY_FOUR_HOURS) }
    var selectedPreset by remember { mutableStateOf(McpPermissionPreset.BLIND_USE_ONLY) }
    var selectedFolderId by remember { mutableStateOf<String?>(null) }
    var showConfirmDialog by remember { mutableStateOf(false) }
    var confirmError by remember { mutableStateOf<String?>(null) }
    var revealedToken by remember { mutableStateOf<IssuedMcpToken?>(null) }
    var feedbackMessage by remember { mutableStateOf<String?>(null) }

    DisposableEffect(revealedToken) {
        val current = revealedToken
        onDispose { current?.close() }
    }

    CreateTokenCard(
        tokenName, { tokenName = it },
        selectedTtl, { selectedTtl = it },
        selectedPreset, { selectedPreset = it },
        state.folders, selectedFolderId, { selectedFolderId = it },
        actions != null && !state.isBusy,
    ) {
        confirmError = null
        showConfirmDialog = true
    }

    ActiveTokensCard(
        state = state,
        enabled = actions != null && !state.isBusy,
        onRevoke = { tokenId -> scope.launch { actions?.revokeToken(tokenId) } },
        onRevokeAll = { scope.launch { actions?.revokeAllTokens() } },
    )

    ClientSetupCard(state) { snippet ->
        actions?.copyPlainText(snippet)
        feedbackMessage = "copied"
    }

    McpFeedbackAndDialogs(
        feedbackMessage, state.errorMessage, showConfirmDialog, confirmError,
        tokenName.trim(), selectedTtl, selectedPreset, selectedFolderId, revealedToken, actions,
        onDismissConfirm = { showConfirmDialog = false; confirmError = null },
        onConfirmError = { confirmError = it },
        onIssued = { issued ->
            showConfirmDialog = false; confirmError = null; tokenName = ""; revealedToken = issued
        },
        onCopyToken = { issued ->
            scope.launch {
                actions?.copySensitiveToken(issued.bearerToken)
                feedbackMessage = "copied"
            }
        },
        onDismissReveal = { issued -> issued.close(); revealedToken = null },
    )
}

@Suppress("LongParameterList")
@Composable
private fun McpFeedbackAndDialogs(
    feedbackMessage: String?,
    errorMessage: String?,
    showConfirmDialog: Boolean,
    confirmError: String?,
    tokenName: String,
    selectedTtl: McpTokenTtl,
    selectedPreset: McpPermissionPreset,
    selectedFolderId: String?,
    revealedToken: IssuedMcpToken?,
    actions: McpAccessActions?,
    onDismissConfirm: () -> Unit,
    onConfirmError: (String) -> Unit,
    onIssued: (IssuedMcpToken) -> Unit,
    onCopyToken: (IssuedMcpToken) -> Unit,
    onDismissReveal: (IssuedMcpToken) -> Unit,
) {
    feedbackMessage?.let {
        Text(
            stringResource(Res.string.mcp_copied),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.testTag("mcp.feedback"),
        )
    }
    errorMessage?.let { error ->
        Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    if (showConfirmDialog && actions != null) {
        McpConfirmAndIssue(
            tokenName = tokenName,
            selectedTtl = selectedTtl,
            selectedPreset = selectedPreset,
            selectedFolderId = selectedFolderId,
            actions = actions,
            errorMessage = confirmError,
            onDismiss = onDismissConfirm,
            onError = onConfirmError,
            onIssued = onIssued,
        )
    }
    revealedToken?.let { issued ->
        OneTimeTokenRevealDialog(
            issued = issued,
            onCopy = { onCopyToken(issued) },
            onDismiss = { onDismissReveal(issued) },
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun McpConfirmAndIssue(
    tokenName: String,
    selectedTtl: McpTokenTtl,
    selectedPreset: McpPermissionPreset,
    selectedFolderId: String?,
    actions: McpAccessActions,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onError: (String) -> Unit,
    onIssued: (IssuedMcpToken) -> Unit,
) {
    val scope = rememberCoroutineScope()
    MasterPasswordConfirmDialog(
        errorMessage = errorMessage,
        onDismiss = onDismiss,
        onConfirm = { password ->
            scope.launch {
                actions.issueToken(tokenName, selectedTtl, selectedPreset, selectedFolderId, password)
                    .onSuccess(onIssued)
                    .onFailure { onError(it.message ?: "Unable to create MCP token") }
            }
        },
    )
}

@Suppress("LongParameterList")
@Composable
private fun CreateTokenCard(
    tokenName: String,
    onTokenNameChange: (String) -> Unit,
    selectedTtl: McpTokenTtl,
    onTtlSelected: (McpTokenTtl) -> Unit,
    selectedPreset: McpPermissionPreset,
    onPresetSelected: (McpPermissionPreset) -> Unit,
    folders: List<McpFolderOption>,
    selectedFolderId: String?,
    onFolderSelected: (String?) -> Unit,
    enabled: Boolean,
    onCreateClick: () -> Unit,
) {
    EditorialSectionLabel(stringResource(Res.string.mcp_section_create))
    EditorialPanel(Modifier.fillMaxWidth().testTag("mcp.createCard")) {
        OutlinedTextField(
            value = tokenName,
            onValueChange = onTokenNameChange,
            label = { Text(stringResource(Res.string.mcp_token_name)) },
            placeholder = { Text(stringResource(Res.string.mcp_token_name_placeholder)) },
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().testTag("mcp.tokenName"),
        )
        McpChipSelector(
            label = stringResource(Res.string.mcp_expiration),
            selected = selectedTtl,
            options = McpTokenTtl.entries.map {
                McpChipOption(it, stringResource(it.labelRes()), "mcp.ttl.${it.name}")
            },
            onSelected = onTtlSelected,
            enabled = enabled,
        )
        McpChipSelector(
            label = stringResource(Res.string.mcp_permissions),
            selected = selectedPreset,
            options = McpPermissionPreset.entries.map {
                McpChipOption(it, stringResource(it.labelRes()), "mcp.preset.${it.name}")
            },
            onSelected = onPresetSelected,
            enabled = enabled,
        )
        if (folders.isNotEmpty()) {
            val allLabel = stringResource(Res.string.mcp_all_folders)
            val allOptions = listOf(McpChipOption<String?>(null, allLabel, "mcp.folder.all")) +
                folders.map { McpChipOption(it.id, it.label, "mcp.folder.${it.id ?: "all"}") }
            McpChipSelector(
                label = stringResource(Res.string.mcp_folder_scope),
                selected = selectedFolderId,
                options = allOptions,
                onSelected = onFolderSelected,
                enabled = enabled,
            )
        }
        Button(
            onClick = onCreateClick,
            enabled = enabled && tokenName.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("mcp.create"),
        ) { Text(stringResource(Res.string.mcp_create_token)) }
    }
}

@Composable
private fun ClientSetupCard(
    state: McpAccessState,
    onCopySnippet: (String) -> Unit,
) {
    if (state.clientOptions.isEmpty()) return
    var selectedId by remember(state.clientOptions) {
        mutableStateOf(state.clientOptions.first().id)
    }
    val selected = state.clientOptions.firstOrNull { it.id == selectedId } ?: state.clientOptions.first()

    EditorialSectionLabel(stringResource(Res.string.mcp_section_setup))
    EditorialPanel(Modifier.fillMaxWidth().testTag("mcp.setupCard")) {
        McpChipSelector(
            label = stringResource(Res.string.mcp_client),
            selected = selected.id,
            options = state.clientOptions.map {
                McpChipOption(it.id, it.label, "mcp.client.${it.id}")
            },
            onSelected = { selectedId = it },
            enabled = true,
        )
        if (state.executablePath.isNotBlank()) {
            Text(
                stringResource(Res.string.mcp_binary_path, state.executablePath),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    textDirection = TextDirection.Ltr,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth().testTag("mcp.configSnippet"),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            SelectionContainer {
                Text(
                    selected.snippet,
                    modifier = Modifier.padding(12.dp),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                )
            }
        }
        OutlinedButton(
            onClick = { onCopySnippet(selected.snippet) },
            modifier = Modifier.fillMaxWidth().testTag("mcp.copyConfig"),
        ) {
            Icon(Icons.Default.ContentCopy, contentDescription = null)
            Text(
                stringResource(Res.string.mcp_copy_config),
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

@Composable
private fun ActiveTokensCard(
    state: McpAccessState,
    enabled: Boolean,
    onRevoke: (String) -> Unit,
    onRevokeAll: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        EditorialSectionLabel(stringResource(Res.string.mcp_section_tokens))
        if (state.tokens.isNotEmpty()) {
            TextButton(
                onClick = onRevokeAll,
                enabled = enabled,
                modifier = Modifier.testTag("mcp.revokeAll"),
            ) {
                Text(stringResource(Res.string.mcp_revoke_all))
            }
        }
    }
    EditorialPanel(Modifier.fillMaxWidth().testTag("mcp.tokensCard")) {
        if (state.tokens.isEmpty()) {
            Text(
                stringResource(Res.string.mcp_no_tokens),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            state.tokens.forEachIndexed { idx, token ->
                if (idx > 0) EditorialRowDivider()
                ActiveTokenRow(token, enabled) { onRevoke(token.tokenId) }
            }
        }
        EditorialRowDivider()
        Text(stringResource(Res.string.mcp_recent_activity), style = MaterialTheme.typography.titleSmall)
        if (state.auditRecords.isEmpty()) {
            Text(
                stringResource(Res.string.mcp_no_activity),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            state.auditRecords.take(5).forEach { entry ->
                val summary = listOf(entry.tool, entry.outcome).joinToString(" · ")
                Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ActiveTokenRow(
    token: McpTokenDisplay,
    enabled: Boolean,
    onRevoke: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("mcp.tokenRow"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(token.name, style = MaterialTheme.typography.titleSmall)
            val expiryText = when {
                token.isLocked -> stringResource(Res.string.mcp_status_locked)
                token.isExpired -> stringResource(Res.string.mcp_status_expired)
                token.expiresAt == null -> stringResource(Res.string.mcp_ttl_never)
                else -> stringResource(Res.string.mcp_uses_count, token.useCount)
            }
            val metaLine = listOf(stringResource(token.preset.labelRes()), expiryText).joinToString(" · ")
            Text(
                metaLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        EditorialBadge(
            text = if (token.expiresAt == null) {
                stringResource(Res.string.mcp_ttl_never)
            } else {
                stringResource(Res.string.mcp_uses_count, token.useCount)
            },
            highlighted = !token.isExpired && !token.isLocked,
        )
        TextButton(
            onClick = onRevoke,
            enabled = enabled,
            modifier = Modifier.testTag("mcp.revoke.${token.tokenId}"),
        ) {
            Text(stringResource(Res.string.mcp_revoke))
        }
    }
}

private data class McpChipOption<T>(
    val value: T,
    val label: String,
    val testTag: String,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> McpChipSelector(
    label: String,
    selected: T,
    options: List<McpChipOption<T>>,
    onSelected: (T) -> Unit,
    enabled: Boolean,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEach { option ->
                FilterChip(
                    selected = option.value == selected,
                    onClick = { onSelected(option.value) },
                    enabled = enabled,
                    label = { Text(option.label) },
                    modifier = Modifier.testTag(option.testTag),
                )
            }
        }
    }
}

@Composable
private fun MasterPasswordConfirmDialog(
    errorMessage: String?,
    onDismiss: () -> Unit,
    onConfirm: (SensitiveText) -> Unit,
) {
    var passwordInput by remember { mutableStateOf("") }
    PassVaultAdaptiveSheetDialog(
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.mcp_confirm_title),
        modifier = Modifier.testTag("mcp.confirmDialog"),
        confirmAction = {
            TextButton(
                onClick = {
                    val secret = SensitiveText.from(passwordInput)
                    passwordInput = ""
                    onConfirm(secret)
                },
                enabled = passwordInput.isNotEmpty(),
                modifier = Modifier.testTag("mcp.confirmSubmit"),
            ) {
                Text(stringResource(Res.string.exp_confirm))
            }
        },
        dismissAction = {
            TextButton(onClick = { passwordInput = ""; onDismiss() }) {
                Text(stringResource(Res.string.exp_cancel))
            }
        },
    ) {
        Text(stringResource(Res.string.mcp_confirm_body), style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
            value = passwordInput,
            onValueChange = { passwordInput = it },
            label = { Text(stringResource(Res.string.mcp_master_password)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("mcp.confirmPassword"),
        )
        errorMessage?.let { msg ->
            Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun OneTimeTokenRevealDialog(
    issued: IssuedMcpToken,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
) {
    val rendered = remember(issued) { issued.bearerToken.toStringUnsafe() }
    PassVaultAdaptiveSheetDialog(
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.mcp_reveal_title),
        modifier = Modifier.testTag("mcp.revealDialog"),
        dismissible = false,
        confirmAction = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("mcp.revealDone")) {
                Text(stringResource(Res.string.mcp_done))
            }
        },
        dismissAction = {
            TextButton(onClick = onCopy, modifier = Modifier.testTag("mcp.copyToken")) {
                Text(stringResource(Res.string.mcp_copy_token))
            }
        },
    ) {
        Text(stringResource(Res.string.mcp_reveal_warning), style = MaterialTheme.typography.bodyMedium)
        Surface(
            modifier = Modifier.fillMaxWidth().testTag("mcp.revealedToken"),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            SelectionContainer {
                Text(
                    rendered,
                    modifier = Modifier.padding(12.dp),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                )
            }
        }
    }
}

private fun McpTokenTtl.labelRes(): StringResource = when (this) {
    McpTokenTtl.FIFTEEN_MINUTES -> Res.string.mcp_ttl_15m
    McpTokenTtl.ONE_HOUR -> Res.string.mcp_ttl_1h
    McpTokenTtl.TWENTY_FOUR_HOURS -> Res.string.mcp_ttl_24h
    McpTokenTtl.SEVEN_DAYS -> Res.string.mcp_ttl_7d
    McpTokenTtl.THIRTY_DAYS -> Res.string.mcp_ttl_30d
    McpTokenTtl.NEVER -> Res.string.mcp_ttl_never
}

private fun McpPermissionPreset.labelRes(): StringResource = when (this) {
    McpPermissionPreset.BLIND_USE_ONLY -> Res.string.mcp_preset_blind
    McpPermissionPreset.READ_AND_USE -> Res.string.mcp_preset_read_use
    McpPermissionPreset.READ_CREATE_EDIT -> Res.string.mcp_preset_read_edit
    McpPermissionPreset.FULL_CONTROL -> Res.string.mcp_preset_full
}
