package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.designsystem.components.VaultChoice
import com.passvault.core.designsystem.components.VaultSwitcherBar
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.vault.VaultCatalogEntry
import com.passvault.core.domain.vault.VaultSecurityMode
import com.passvault.feature.vault.ui.LocalVaultCatalogControls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

@Composable
internal fun SessionExpansionBindings(session: VaultSessionState, content: @Composable () -> Unit) {
    val services = koinInject<ExpansionServices>()
    // Key only the capability collection. The navigation host retains its own lock cleanup lifecycle.
    val bindings = key(session, services) {
        val updates = remember(session, services) {
            flow {
                val platform = services.platform
                if (session is VaultSessionState.Unlocked && platform != null) {
                    emitAll(platform.observe(session.sessionId))
                }
            }.catch { emit(ExpansionBindings()) }
        }
        updates.collectAsState(ExpansionBindings()).value
    }
    val catalog = bindings.catalog
    val controls: (@Composable () -> Unit)? = if (catalog == null) null else {
        { key(catalog, session) { CatalogControls(catalog) } }
    }
    CompositionLocalProvider(
        LocalExpansionSession provides (session as? VaultSessionState.Unlocked)?.sessionId,
        LocalExpansionBindings provides bindings, LocalVaultCatalogControls provides controls, content = content,
    )
}

private enum class CatalogCommand(val title: StringResource) {
    Create(Res.string.item_vault_create), Rename(Res.string.item_vault_rename),
    Switch(Res.string.exp_confirm), Lock(Res.string.ui_lock_vault), Delete(Res.string.item_vault_wipe),
}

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
    choices.singleOrNull { it.id == selected }?.let { active ->
        VaultSwitcherBar(choices, active, { target = it.id; command = CatalogCommand.Switch },
            { target = active.id; command = CatalogCommand.Lock })
    }
    if (failed) ItemAction(Res.string.error_vault_load) { generation++ }
    listOf(CatalogCommand.Create, CatalogCommand.Rename, CatalogCommand.Delete).forEach { action ->
        TextButton(enabled = !failed && (action == CatalogCommand.Create || selected != null),
            onClick = { target = selected; command = action }) { Text(stringResource(action.title)) }
    }
    command?.let { action ->
        CatalogCommandDialog(session, action, target, entries, { command = null }) { generation++ }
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
    val id = target
    AlertDialog(onDismissRequest = { dismiss() }, title = { Text(stringResource(action.title)) }, text = {
        Column {
            if (action != CatalogCommand.Create) entries.singleOrNull { it.id == id }?.let { Text(it.name) }
            if (needsName) {
                OutlinedTextField(name, { name = it }, label = { Text(stringResource(Res.string.item_vault_name)) })
            }
            if (action == CatalogCommand.Delete) Text(stringResource(Res.string.item_wipe_confirm))
            if (needsPassword) {
                SecureTextField(password, { password = it }, label = stringResource(Res.string.ui_password))
            }
        }
    }, confirmButton = {
        ItemAction(action.title, (!needsName || name.isNotBlank()) && (!needsPassword || password.isNotEmpty())) {
            val secret = SensitiveText.from(password)
            password = ""
            try {
                session.execute(action, name, id, secret)
                dismiss()
                updated()
            } finally { secret.clear() }
        }
    }, dismissButton = { TextButton({ dismiss() }) { Text(stringResource(Res.string.action_cancel)) } })
}

private suspend fun CatalogSession.execute(action: CatalogCommand, name: String, id: String?, secret: SensitiveText) {
    when (action) {
        CatalogCommand.Create -> access { it.create(name, secret, VaultSecurityMode.INDEPENDENT_PASSWORD) }
        CatalogCommand.Rename -> access { it.rename(requireNotNull(id), name) }
        CatalogCommand.Switch -> transition { it.switch(requireNotNull(id)) }
        CatalogCommand.Lock -> transition { it.lockAll() }
        CatalogCommand.Delete -> transition { it.deleteWithWipe(requireNotNull(id), secret) }
    }
}
