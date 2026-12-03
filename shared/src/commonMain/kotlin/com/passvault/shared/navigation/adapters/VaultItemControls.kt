package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.item.ItemTemplate
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.shared.di.VaultItemAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.time.Instant
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ItemAction(
    label: org.jetbrains.compose.resources.StringResource,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: suspend () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    TextButton(modifier = modifier, enabled = enabled && !busy, onClick = {
        if (!busy) {
            busy = true
            failed = false
            scope.launch {
                try { onClick() }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { failed = true }
                finally { busy = false }
            }
        }
    }) { Text(stringResource(label)) }
    if (failed) Text(stringResource(Res.string.error_credential_invalid_data))
}

@Composable
internal fun ItemTypeSelector(
    access: VaultItemAccess,
    folder: String?,
    enabled: Boolean,
    created: (CredentialId) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(VaultItemType.LOGIN) }
    Box {
        OutlinedButton({ menu = true }, enabled = enabled) { Text(stringResource(selected.label)) }
        DropdownMenu(menu, { menu = false }) {
            VaultItemType.entries.forEach {
                DropdownMenuItem({ Text(stringResource(it.label)) }, { selected = it; menu = false })
            }
        }
    }
    if (selected != VaultItemType.LOGIN) {
        TypedCreateDialog(access, selected, folder, { selected = VaultItemType.LOGIN }, created)
    }
}

@Composable
private fun TypedCreateDialog(
    access: VaultItemAccess, type: VaultItemType, folder: String?, dismiss: () -> Unit, created: (CredentialId) -> Unit,
) {
    val fields = remember(type) { type.fields() }
    val values = remember(type) { mutableStateListOf<String>().apply { repeat(fields.size) { add("") } } }
    val fileCreator = LocalExpansionBindings.current.createEncryptedFile
    var templates by remember { mutableStateOf(emptyList<ItemTemplate>()) }
    var template by remember { mutableStateOf<ItemTemplate?>(null) }
    val templateValues = remember(template) { mutableStateMapOf<String, String>() }
    var templateError by remember { mutableStateOf(false) }
    if (type == VaultItemType.CUSTOM_TEMPLATE) {
        LaunchedEffect(access) {
            try { templates = access.templates.list() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { templateError = true }
        }
        DisposableEffect(access) { onDispose {
            templates.forEach { t -> t.name.clear(); t.fields.forEach { it.label.clear() } }
        } }
    }
    var title by remember { mutableStateOf("") }
    var expiry by remember { mutableStateOf("") }
    val expiresAt = dateValue(expiry)
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(type.label)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            OutlinedTextField(title, { title = it }, label = { Text(stringResource(Res.string.ui_title)) })
            if (type == VaultItemType.ENCRYPTED_FILE && fileCreator == null) {
                Text(stringResource(Res.string.exp_unavailable))
            }
            if (type == VaultItemType.CUSTOM_TEMPLATE) {
                TemplateFields(templates, template, templateError, templateValues) { template = it }
            } else fields.forEachIndexed { i, label ->
                OutlinedTextField(values[i], { values[i] = it }, label = { Text(stringResource(label)) },
                    visualTransformation = PasswordVisualTransformation())
            }
            ExpiryField(expiry) { expiry = it }
        }
    }, confirmButton = {
        val available = type.canCreate(fileCreator != null, template != null)
        val valid = title.isNotBlank() && (expiry.isEmpty() || expiresAt != null)
        ItemAction(Res.string.action_save, available && valid) {
            if (type == VaultItemType.ENCRYPTED_FILE) {
                requireNotNull(fileCreator)(title, folder?.let(::FolderId), expiresAt)?.let(created)
            } else {
                val draft = ItemDraft(title, folder, expiresAt, type, values)
                draft.save(access, template, templateValues, created)
            }
        }
    }, dismissButton = { TextButton(dismiss) { Text(stringResource(Res.string.action_cancel)) } })
}

private fun dateValue(date: String) = if (date.length == 10)
    runCatching { Instant.parse(date + "T00:00:00Z").toEpochMilliseconds() }.getOrNull() else null

@Composable
private fun ExpiryField(date: String, change: (String) -> Unit) {
    OutlinedTextField(date, change, singleLine = true, label = { Text(stringResource(Res.string.item_expiry)) },
        isError = date.isNotEmpty() && dateValue(date) == null)
}

@Composable
internal fun ItemDetails(
    access: VaultItemAccess, id: CredentialId, changed: () -> Unit, copied: (CredentialId) -> Unit,
) {
    var item by remember(id) { mutableStateOf<VaultItem?>(null) }
    var revisions by remember(id) { mutableStateOf(emptyList<String>()) }
    var failed by remember(id) { mutableStateOf(false) }
    var generation by remember(id) { mutableIntStateOf(0) }
    LaunchedEffect(id, generation) {
        try {
            revisions = access.repository.revisions(id)
            val loaded = requireNotNull(access.repository.get(id))
            item?.clearSensitiveValues()
            item = loaded
            failed = false
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            item?.clearSensitiveValues()
            item = null
            failed = true
        }
    }
    DisposableEffect(id) { onDispose { item?.clearSensitiveValues() } }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
        if (failed) Text(stringResource(Res.string.error_vault_load))
        item?.let { current ->
            key(current.revision) {
                Text(current.title.toStringUnsafe(), style = MaterialTheme.typography.headlineMedium)
                Text(stringResource(current.body.type.label))
                RevealItemFields(current)
                ItemExpiryEditor(access, current) { generation++ }
                var edit by remember { mutableStateOf(false) }
                TextButton({ edit = true }, Modifier.testTag("credential.edit")) {
                    Text(stringResource(Res.string.action_edit))
                }
                if (edit) EditItemMetadata(access, current, { edit = false }) { edit = false; generation++ }
                DuplicateAction(access, id, copied)
                Text(stringResource(Res.string.item_history))
                revisions.forEach { revision ->
                    Text(revision)
                    ItemAction(Res.string.item_restore) {
                        access.repository.restoreRevision(id, revision).clearSensitiveValues()
                        generation++
                    }
                }
                var confirm by remember { mutableStateOf(false) }
                TextButton({ confirm = true }, Modifier.testTag("credential.delete")) {
                    Text(stringResource(Res.string.item_to_trash))
                }
                if (confirm) AlertDialog(onDismissRequest = { confirm = false },
                    text = { Text(stringResource(Res.string.item_trash_notice)) },
                    confirmButton = { ItemAction(Res.string.item_to_trash) { access.trash(id); changed() } },
                    dismissButton = {
                        TextButton({ confirm = false }) { Text(stringResource(Res.string.action_cancel)) }
                    })
            }
        }
    }
}

@Composable
internal fun DuplicateAction(access: VaultItemAccess, id: CredentialId, copied: (CredentialId) -> Unit) {
    ItemAction(Res.string.ui_duplicate) {
        val duplicate = access.repository.duplicateItem(id)
        duplicate.clearSensitiveValues()
        copied(duplicate.id)
    }
}

@Composable
internal fun TrashControls(access: VaultItemAccess, restored: () -> Unit) {
    var rows by remember { mutableStateOf(emptyList<Pair<CredentialId, String>>()) }
    var open by remember { mutableStateOf(false) }
    ItemAction(Res.string.item_trash) {
        if (open) rows = emptyList()
        else {
            val items = access.repository.trash()
            try { rows = items.map { it.id to it.title.toStringUnsafe() } }
            finally { items.forEach(VaultItem::clearSensitiveValues) }
        }
        open = !open
    }
    if (open) rows.forEach { (id, title) ->
        key(id) {
            Text(title)
            ItemAction(Res.string.item_restore) {
                access.repository.restoreFromTrash(id).clearSensitiveValues()
                rows = rows.filterNot { it.first == id }
                restored()
            }
        }
    }
}

@Composable
internal fun LegacyExpiryAction(access: VaultItemAccess, id: CredentialId, saved: () -> Unit) {
    var open by remember(id) { mutableStateOf(false) }
    TextButton({ open = true }) { Text(stringResource(Res.string.item_expiry)) }
    if (open) {
        var date by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { open = false },
            text = { ExpiryField(date) { date = it } },
            confirmButton = {
                ItemAction(Res.string.action_save, dateValue(date) != null) {
                    val current = requireNotNull(access.repository.get(id))
                    try { access.repository.update(current.copy(expiresAt = dateValue(date))).clearSensitiveValues() }
                    finally { current.clearSensitiveValues() }
                    open = false
                    saved()
                }
            },
            dismissButton = { TextButton({ open = false }) { Text(stringResource(Res.string.action_cancel)) } })
    }
}

@Composable
private fun EditItemMetadata(access: VaultItemAccess, item: VaultItem, dismiss: () -> Unit, saved: () -> Unit) {
    var title by remember(item.revision) { mutableStateOf(item.title.toStringUnsafe()) }
    var notes by remember(item.revision) { mutableStateOf(item.notes?.toStringUnsafe().orEmpty()) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(Res.string.action_edit)) }, text = {
        Column {
            OutlinedTextField(title, { title = it }, label = { Text(stringResource(Res.string.ui_title)) })
            OutlinedTextField(notes, { notes = it }, label = { Text(stringResource(Res.string.ui_notes)) },
                visualTransformation = PasswordVisualTransformation())
        }
    }, confirmButton = {
        ItemAction(Res.string.action_save, title.isNotBlank()) {
            val newTitle = SensitiveText.from(title)
            val newNotes = notes.takeIf(String::isNotEmpty)?.let(SensitiveText::from)
            try {
                // Keep every unedited payload field, including values introduced by an import.
                val updated = access.repository.update(item.copy(title = newTitle, notes = newNotes))
                // The repository returns the submitted payload by reference. The screen still owns it.
                updated.title.clear()
                updated.notes?.clear()
                saved()
            } finally {
                newTitle.clear()
                newNotes?.clear()
            }
        }
    }, dismissButton = { TextButton(dismiss) { Text(stringResource(Res.string.action_cancel)) } })
}

@Composable
private fun RevealItemFields(current: VaultItem) {
    var reveal by remember { mutableStateOf(false) }
    TextButton({ reveal = !reveal }) {
        Text(stringResource(if (reveal) Res.string.action_hide else Res.string.action_show))
    }
    if (reveal) {
        current.body.type.fields().zip(current.body.displayValues()).forEach { (label, value) ->
            if (value.isNotEmpty()) Text(stringResource(label) + " · " + value)
        }
        current.notes?.let { Text(it.toStringUnsafe()) }
        current.fields.forEach { Text(it.name + " · " + it.value.toStringUnsafe()) }
    }
}

@Composable
private fun ItemExpiryEditor(access: VaultItemAccess, current: VaultItem, updated: () -> Unit) {
    val original = current.expiresAt?.let {
        Instant.fromEpochMilliseconds(it).toString().substringBefore('T')
    }.orEmpty()
    var date by remember { mutableStateOf(original) }
    ExpiryField(date) { date = it }
    ItemAction(Res.string.action_save, date != original && (date.isEmpty() || dateValue(date) != null)) {
        access.repository.update(current.copy(expiresAt = dateValue(date))).clearSensitiveValues()
        updated()
    }
}

@Composable
private fun TemplateFields(
    templates: List<ItemTemplate>,
    template: ItemTemplate?,
    templateError: Boolean,
    templateValues: MutableMap<String, String>,
    select: (ItemTemplate) -> Unit,
) {
    if (templateError || templates.isEmpty()) Text(stringResource(Res.string.exp_unavailable))
    templates.forEach { option ->
        FilterChip(selected = template == option, onClick = { select(option) },
            label = { Text(option.name.toStringUnsafe()) })
    }
    template?.fields?.forEach { field ->
        OutlinedTextField(templateValues[field.id].orEmpty(), { templateValues[field.id] = it },
            label = { Text(field.label.toStringUnsafe()) }, visualTransformation = PasswordVisualTransformation())
    }
}

private fun VaultItemType.canCreate(hasFileCreator: Boolean, hasTemplate: Boolean) = when (this) {
    VaultItemType.ENCRYPTED_FILE -> hasFileCreator
    VaultItemType.CUSTOM_TEMPLATE -> hasTemplate
    else -> true
}

private class ItemDraft(
    val title: String,
    val folder: String?,
    val expiresAt: Long?,
    val type: VaultItemType,
    val values: List<String>,
)

private suspend fun ItemDraft.save(
    access: VaultItemAccess,
    selectedTemplate: ItemTemplate?,
    templateValues: Map<String, String>,
    created: (CredentialId) -> Unit,
) {
    val secrets = templateValues.mapValues { SensitiveText.from(it.value) }
    try {
        val customFields = selectedTemplate?.instantiateFields(secrets).orEmpty()
        val item = VaultItem(
            CredentialId(""), "", SensitiveText.from(title), selectedTemplate?.instantiate() ?: type.payload(values),
            fields = customFields, expiresAt = expiresAt, folder = folder?.let(::FolderId),
            createdAt = 0, updatedAt = 0,
        )
        try {
            val saved = access.repository.create(item)
            saved.clearSensitiveValues()
            created(saved.id)
        } finally { item.clearSensitiveValues() }
    } finally { secrets.values.forEach(SensitiveText::clear) }
}
