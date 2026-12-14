package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.vault.VaultCatalogEntry
import com.passvault.core.domain.vault.VaultSecurityMode
import com.passvault.feature.vault.ui.LocalVaultCatalogControls
import com.passvault.shared.di.ActiveVaultSlot
import kotlinx.coroutines.CancellationException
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

@Composable
private fun VaultOverflowMenu(
    entries: List<VaultCatalogEntry>,
    canRename: Boolean,
    onRename: () -> Unit,
    onDelete: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var choosingDelete by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { choosingDelete = false; expanded = true }) {
            Icon(Icons.Default.MoreVert, stringResource(Res.string.workspace_vault_actions))
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            if (!choosingDelete) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.item_vault_rename)) },
                    leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                    enabled = canRename,
                    onClick = {
                        expanded = false
                        onRename()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.item_vault_wipe)) },
                    leadingIcon = { Icon(Icons.Default.DeleteForever, contentDescription = null) },
                    enabled = entries.size > 1,
                    colors = MenuDefaults.itemColors(
                        textColor = MaterialTheme.colorScheme.error,
                        leadingIconColor = MaterialTheme.colorScheme.error,
                    ),
                    onClick = { choosingDelete = true },
                )
            } else {
                entries.forEach { entry ->
                    DropdownMenuItem(text = { Text(entry.name) }, onClick = {
                        expanded = false
                        choosingDelete = false
                        onDelete(entry.id)
                    })
                }
            }
        }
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
    var password by remember(action, target) { mutableStateOf("") }
    var name by remember(action, target) { mutableStateOf("") }
    val needsName = action == CatalogCommand.Create || action == CatalogCommand.Rename
    val needsPassword = action == CatalogCommand.Create || action == CatalogCommand.Delete
    val formValid = (!needsName || name.isNotBlank()) && (!needsPassword || password.isNotEmpty())
    val confirmModifier = when (action) {
        CatalogCommand.Create -> Modifier.testTag("item_vault_create")
        CatalogCommand.Switch -> Modifier.testTag("exp_confirm")
        else -> Modifier
    }
    AlertDialog(
        modifier = Modifier.projectDialogTestTags(),
        onDismissRequest = dismiss,
        title = { Text(stringResource(action.title)) },
        text = {
            Column {
                if (action != CatalogCommand.Create) {
                    entries.singleOrNull { it.id == target }?.let { Text(it.name) }
                }
                if (needsName) {
                    OutlinedTextField(
                        name, { name = it },
                        modifier = Modifier.testTag("item_vault_name"),
                        label = { Text(stringResource(Res.string.item_vault_name)) },
                        singleLine = true,
                    )
                }
                if (action == CatalogCommand.Delete) Text(stringResource(Res.string.item_wipe_confirm))
                if (needsPassword) {
                    SecureTextField(
                        password, { password = it },
                        modifier = Modifier.testTag("ui_password"),
                        label = stringResource(Res.string.ui_password),
                    )
                }
            }
        },
        confirmButton = {
            ItemAction(action.title, formValid, confirmModifier) {
                val secret = SensitiveText.from(password)
                password = ""
                try {
                    session.execute(action, name, target, secret)
                    dismiss()
                    updated()
                } finally {
                    secret.clear()
                }
            }
        },
        dismissButton = { TextButton(dismiss) { Text(stringResource(Res.string.action_cancel)) } },
    )
}

internal suspend fun CatalogSession.execute(action: CatalogCommand, name: String, id: String?, secret: SensitiveText) {
    when (action) {
        CatalogCommand.Create -> access { it.create(name, secret, VaultSecurityMode.INDEPENDENT_PASSWORD) }
        CatalogCommand.Rename -> access { it.rename(requireNotNull(id), name) }
        CatalogCommand.Switch -> transition { it.switch(requireNotNull(id)) }
        CatalogCommand.Lock -> transition { it.lockAll() }
        CatalogCommand.Delete -> transition { it.deleteWithWipe(requireNotNull(id), secret) }
    }
}
