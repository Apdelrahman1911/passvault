package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import com.passvault.core.designsystem.components.PassVaultAdaptiveDropDown
import io.github.nativra.ui.ExperimentalNativraUiApi
import io.github.nativra.ui.button.AdaptiveIconButton
import io.github.nativra.ui.dropdown.AdaptiveDropDownItem
import io.github.nativra.ui.dropdown.AdaptiveDropDownSection
import io.github.nativra.ui.progress.AdaptiveCircularProgressIndicator
import io.github.nativra.ui.uikit.UIKitImage
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.designsystem.components.VaultChoice
import com.passvault.core.designsystem.components.VaultSwitcherBar
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.platform.projectDialogTestTags
import com.passvault.core.domain.model.MasterPasswordPolicy
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.model.codePointLength
import com.passvault.core.domain.model.hasWellFormedUnicode
import com.passvault.core.domain.vault.VaultCatalogEntry
import com.passvault.core.domain.vault.VaultSecurityMode
import com.passvault.feature.vault.ui.LocalVaultCatalogControls
import com.passvault.shared.di.ActiveVaultSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.currentKoinScope
import org.koin.compose.koinInject

@Composable
internal fun SessionExpansionBindings(session: VaultSessionState, content: @Composable () -> Unit) {
    val services = koinInject<ExpansionServices>()
    // Key only the capability collection. The navigation host retains its own lock cleanup lifecycle.
    val bindings = key(session, services) {
        val updates = remember(session, services) { services.observe(session) }
        updates.collectAsState(ExpansionBindings()).value
    }
    val slot = currentKoinScope().getOrNull<ActiveVaultSlot>()
    val catalog = remember(bindings.catalog, slot, session) {
        bindings.catalog ?: (session as? VaultSessionState.Unlocked)?.let { slot?.catalogSession(it.sessionId) }
    }
    val controls: (@Composable () -> Unit)? = if (catalog == null) null else {
        { key(catalog, session) { CatalogControls(catalog) } }
    }
    CompositionLocalProvider(
        LocalExpansionSession provides (session as? VaultSessionState.Unlocked)?.sessionId,
        LocalExpansionBindings provides bindings.copy(catalog = catalog),
        LocalVaultCatalogControls provides controls, content = content,
    )
}

internal enum class CatalogCommand(val title: StringResource) {
    Create(Res.string.item_vault_create), Rename(Res.string.item_vault_rename),
    Switch(Res.string.exp_confirm), Lock(Res.string.ui_lock_vault), Delete(Res.string.item_vault_wipe),
}

/**
 * Multi-vault controls grouped in one compact card: the active-vault switcher (with lock-all) on top and a single
 * action row below. "Create vault" stays directly visible; rename and permanent deletion live in an overflow menu
 * so they do not consume vertical space above the item list. The action row is hidden while a command dialog is
 * open so the dialog owns the only "Create vault" button.
 */
@Composable
private fun CatalogControls(session: CatalogSession) {
    var entries by remember { mutableStateOf(emptyList<VaultCatalogEntry>()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var target by remember { mutableStateOf<String?>(null) }
    var command by remember { mutableStateOf<CatalogCommand?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(session, generation) {
        try {
            session.access { catalog ->
                entries = catalog.list()
                selected = catalog.selected()?.id
            }
            failed = false
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { entries = emptyList(); failed = true }
    }
    val choices = entries.map { VaultChoice(it.id, it.name, MaterialTheme.colorScheme.primary, it.id != selected) }
    val action = command
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 10.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            choices.singleOrNull { it.id == selected }?.let { active ->
                VaultSwitcherBar(choices, active, {
                    if (it.id != selected) {
                        target = it.id
                        command = CatalogCommand.Switch
                    }
                }, { target = active.id; command = CatalogCommand.Lock }, Modifier.padding(end = 4.dp))
            }
            if (failed) ItemAction(Res.string.error_vault_load) { generation++ }
            if (action == null) {
                CatalogActionRow(
                    entries = entries,
                    enabled = !failed,
                    canRename = !failed && selected != null,
                    onCreate = { command = CatalogCommand.Create },
                    onRename = {
                        target = selected
                        command = CatalogCommand.Rename
                    },
                    onDelete = { target = it; command = CatalogCommand.Delete },
                )
            }
        }
    }
    if (action != null) {
        CatalogCommandDialog(session, action, target, entries, { command = null }) { generation++ }
    }
}

@Composable
private fun CatalogActionRow(
    entries: List<VaultCatalogEntry>,
    enabled: Boolean,
    canRename: Boolean,
    onCreate: () -> Unit,
    onRename: () -> Unit,
    onDelete: (String) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            enabled = enabled,
            onClick = onCreate,
            modifier = Modifier.testTag("item_vault_create"),
            contentPadding = PaddingValues(start = 8.dp, end = 12.dp),
        ) {
            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                stringResource(Res.string.item_vault_create),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.weight(1f))
        VaultOverflowMenu(entries = entries, canRename = canRename, onRename = onRename, onDelete = onDelete)
    }
}

@OptIn(ExperimentalNativraUiApi::class)
@Composable
private fun VaultOverflowMenu(
    entries: List<VaultCatalogEntry>,
    canRename: Boolean,
    onRename: () -> Unit,
    onDelete: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var choosingDelete by remember { mutableStateOf(false) }
    val renameLabel = stringResource(Res.string.item_vault_rename)
    val wipeLabel = stringResource(Res.string.item_vault_wipe)
    val iosSections = vaultOverflowIosSections(
        entries = entries,
        canRename = canRename,
        renameLabel = renameLabel,
        wipeLabel = wipeLabel,
        onRename = { expanded = false; onRename() },
        onDelete = { id -> expanded = false; onDelete(id) },
    )
    Box {
        AdaptiveIconButton(onClick = { choosingDelete = false; expanded = true }) {
            Icon(Icons.Default.MoreVert, stringResource(Res.string.workspace_vault_actions))
        }
        PassVaultAdaptiveDropDown(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            iosItems = emptyList(),
            anchorAlignment = Alignment.BottomEnd,
            iosSections = iosSections,
        ) {
            VaultOverflowMaterialItems(
                entries = entries,
                canRename = canRename,
                choosingDelete = choosingDelete,
                renameLabel = renameLabel,
                wipeLabel = wipeLabel,
                onRename = { expanded = false; onRename() },
                onChooseDelete = { choosingDelete = true },
                onDelete = { id -> expanded = false; choosingDelete = false; onDelete(id) },
            )
        }
    }
}

private fun vaultOverflowIosSections(
    entries: List<VaultCatalogEntry>,
    canRename: Boolean,
    renameLabel: String,
    wipeLabel: String,
    onRename: () -> Unit,
    onDelete: (String) -> Unit,
): List<AdaptiveDropDownSection> = buildList {
    add(
        AdaptiveDropDownSection(
            items = listOf(
                AdaptiveDropDownItem(
                    title = renameLabel,
                    iosIcon = UIKitImage.SystemName("pencil"),
                    isDisabled = !canRename,
                    onClick = onRename,
                ),
            ),
        ),
    )
    if (entries.size > 1) {
        add(
            AdaptiveDropDownSection(
                title = wipeLabel,
                items = entries.map { entry ->
                    AdaptiveDropDownItem(
                        title = entry.name,
                        iosIcon = UIKitImage.SystemName("trash"),
                        isDestructive = true,
                        onClick = { onDelete(entry.id) },
                    )
                },
            ),
        )
    }
}

@Composable
private fun VaultOverflowMaterialItems(
    entries: List<VaultCatalogEntry>,
    canRename: Boolean,
    choosingDelete: Boolean,
    renameLabel: String,
    wipeLabel: String,
    onRename: () -> Unit,
    onChooseDelete: () -> Unit,
    onDelete: (String) -> Unit,
) {
    if (!choosingDelete) {
        DropdownMenuItem(
            text = { Text(renameLabel) },
            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
            enabled = canRename,
            onClick = onRename,
        )
        DropdownMenuItem(
            text = { Text(wipeLabel) },
            leadingIcon = { Icon(Icons.Default.DeleteForever, contentDescription = null) },
            enabled = entries.size > 1,
            colors = MenuDefaults.itemColors(
                textColor = MaterialTheme.colorScheme.error,
                leadingIconColor = MaterialTheme.colorScheme.error,
            ),
            onClick = onChooseDelete,
        )
    } else {
        entries.forEach { entry ->
            DropdownMenuItem(text = { Text(entry.name) }, onClick = { onDelete(entry.id) })
        }
    }
}

internal enum class CatalogPasswordIssue {
    INVALID_UNICODE,
    TOO_SHORT,
    TOO_LONG,
    PREDICTABLE,
}

internal fun validateCatalogCreatePassword(password: String): CatalogPasswordIssue? = when {
    password.isEmpty() -> null
    !password.hasWellFormedUnicode() -> CatalogPasswordIssue.INVALID_UNICODE
    password.codePointLength() < MasterPasswordPolicy.MIN_LENGTH -> CatalogPasswordIssue.TOO_SHORT
    password.codePointLength() > MasterPasswordPolicy.MAX_LENGTH -> CatalogPasswordIssue.TOO_LONG
    !MasterPasswordPolicy.accepts(password) -> CatalogPasswordIssue.PREDICTABLE
    else -> null
}

@Composable
private fun CatalogPasswordIssue.messageText(): String = when (this) {
    CatalogPasswordIssue.INVALID_UNICODE -> stringResource(Res.string.error_master_password_invalid)
    CatalogPasswordIssue.TOO_SHORT ->
        stringResource(Res.string.error_master_password_too_short, MasterPasswordPolicy.MIN_LENGTH)
    CatalogPasswordIssue.TOO_LONG ->
        stringResource(Res.string.error_master_password_too_long, MasterPasswordPolicy.MAX_LENGTH)
    CatalogPasswordIssue.PREDICTABLE -> stringResource(Res.string.error_master_password_predictable)
}

private class CatalogDialogState(val action: CatalogCommand) {
    var name by mutableStateOf("")
    var password by mutableStateOf("")
    var busy by mutableStateOf(false)
    var submitError by mutableStateOf<StringResource?>(null)

    val needsName: Boolean get() = action == CatalogCommand.Create || action == CatalogCommand.Rename
    val needsPassword: Boolean get() = action == CatalogCommand.Create || action == CatalogCommand.Delete
    val passwordIssue: CatalogPasswordIssue?
        get() = if (action == CatalogCommand.Create) validateCatalogCreatePassword(password) else null
    val formValid: Boolean
        get() = (!needsName || name.isNotBlank()) && when (action) {
            CatalogCommand.Create -> MasterPasswordPolicy.accepts(password)
            CatalogCommand.Delete -> password.isNotEmpty()
            else -> true
        }
}

private fun CatalogCommand.confirmTag(): Modifier = when (this) {
    CatalogCommand.Create -> Modifier.testTag("item_vault_create")
    CatalogCommand.Switch -> Modifier.testTag("exp_confirm")
    else -> Modifier
}

private suspend fun submitCatalogDialog(
    state: CatalogDialogState,
    session: CatalogSession,
    target: String?,
    onSuccess: () -> Unit,
) {
    state.busy = true
    state.submitError = null
    val secret = SensitiveText.from(state.password)
    try {
        session.execute(state.action, state.name.trim(), target, secret)
        state.password = ""
        onSuccess()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        state.submitError = if (state.action == CatalogCommand.Delete) {
            Res.string.error_unlock_failed
        } else {
            Res.string.error_vault_load
        }
    } finally {
        secret.clear()
        state.busy = false
    }
}

@Composable
private fun CatalogCommandDialog(
    session: CatalogSession,
    action: CatalogCommand,
    target: String?,
    entries: List<VaultCatalogEntry>,
    dismiss: () -> Unit,
    updated: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val state = remember(action, target) {
        CatalogDialogState(action).apply {
            if (action == CatalogCommand.Rename) {
                name = entries.firstOrNull { it.id == target }?.name.orEmpty()
            }
        }
    }
    val closeDialog: () -> Unit = {
        state.password = ""
        dismiss()
    }
    AlertDialog(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp).projectDialogTestTags(),
        onDismissRequest = { if (!state.busy) closeDialog() },
        title = { Text(stringResource(action.title)) },
        text = { CatalogCommandDialogBody(state, target, entries) },
        confirmButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.busy) {
                    AdaptiveCircularProgressIndicator(
                        Modifier.padding(end = 8.dp).size(18.dp),
                        strokeWidth = 2.dp,
                    )
                }
                TextButton(
                    modifier = action.confirmTag(),
                    enabled = state.formValid && !state.busy,
                    onClick = {
                        if (!state.busy && state.formValid) {
                            scope.launch {
                                submitCatalogDialog(state, session, target) {
                                    dismiss()
                                    updated()
                                }
                            }
                        }
                    },
                ) { Text(stringResource(action.title)) }
            }
        },
        dismissButton = {
            TextButton(closeDialog, enabled = !state.busy) { Text(stringResource(Res.string.action_cancel)) }
        },
    )
}

@Composable
private fun CatalogCommandDialogBody(
    state: CatalogDialogState,
    target: String?,
    entries: List<VaultCatalogEntry>,
) {
    val submitError = state.submitError
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (state.action != CatalogCommand.Create) {
            entries.singleOrNull { it.id == target }?.let { Text(it.name) }
        }
        if (state.needsName) CatalogNameField(state)
        if (state.action == CatalogCommand.Delete) Text(stringResource(Res.string.item_wipe_confirm))
        if (state.needsPassword) CatalogPasswordField(state)
        if (!state.needsName && !state.needsPassword && submitError != null) {
            Text(
                stringResource(submitError),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun CatalogNameField(state: CatalogDialogState) {
    val inlineError = state.submitError?.takeUnless { state.needsPassword }
    OutlinedTextField(
        state.name,
        { state.name = it; state.submitError = null },
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth().testTag("item_vault_name"),
        label = { Text(stringResource(Res.string.item_vault_name)) },
        singleLine = true,
        isError = inlineError != null,
        supportingText = inlineError?.let { res ->
            { Text(stringResource(res), color = MaterialTheme.colorScheme.error) }
        },
    )
}

@Composable
private fun CatalogPasswordField(state: CatalogDialogState) {
    val inlineError = state.passwordIssue?.messageText() ?: state.submitError?.let { stringResource(it) }
    val supporting = if (state.action == CatalogCommand.Create && inlineError == null) {
        stringResource(Res.string.ui_use_at_least_12_characters)
    } else {
        null
    }
    SecureTextField(
        value = state.password,
        onValueChange = { state.password = it; state.submitError = null },
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth().testTag("ui_password"),
        label = stringResource(Res.string.ui_password),
        supportingText = supporting,
        errorMessage = inlineError,
    )
}

internal suspend fun CatalogSession.execute(action: CatalogCommand, name: String, id: String?, secret: SensitiveText) {
    when (action) {
        CatalogCommand.Create -> access { it.create(name, secret, VaultSecurityMode.INDEPENDENT_PASSWORD) }
        CatalogCommand.Rename -> access { it.rename(requireNotNull(id), name) }
        CatalogCommand.Switch -> transition { it.switch(requireNotNull(id)) }
        CatalogCommand.Lock -> transition { it.lockAll() }
        CatalogCommand.Delete -> delete(requireNotNull(id), secret)
    }
}
