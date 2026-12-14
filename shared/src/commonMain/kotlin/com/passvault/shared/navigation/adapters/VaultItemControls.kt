package com.passvault.shared.navigation.adapters

import com.passvault.core.database.item.VaultItemSummary
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Delete
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import com.passvault.core.designsystem.components.EditorialRowDivider
import com.passvault.core.designsystem.components.EditorialBadge
import com.passvault.core.designsystem.components.EditorialIconTile
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.dockAwareBottomPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Event
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.passvault.core.designsystem.components.EditorialActionRow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.platform.projectDialogTestTags
import com.passvault.core.domain.item.ItemTemplate
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.otp.TotpService
import com.passvault.shared.di.VaultItemAccess
import com.passvault.shared.di.summaries
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Instant
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

/**
 * Asynchronous action button. With an [icon] it renders as a full-width grouped action row (used for secondary
 * item actions on the detail screen); without one it keeps the compact text-button form used inside dialogs.
 */
@Composable
internal fun ItemAction(
    label: org.jetbrains.compose.resources.StringResource,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    tonal: Boolean = false,
    onClick: suspend () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val click: () -> Unit = {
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
    }
    if (icon != null) {
        EditorialActionRow(icon, stringResource(label), click, modifier, enabled = enabled && !busy) {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        if (failed) {
            Text(
                stringResource(Res.string.error_credential_invalid_data),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        return
    }
    if (tonal) {
        FilledTonalButton(
            onClick = click, enabled = enabled && !busy, modifier = modifier,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        ) { Text(stringResource(label)) }
    } else {
        TextButton(modifier = modifier, enabled = enabled && !busy, onClick = click) { Text(stringResource(label)) }
    }
    if (busy) CircularProgressIndicator(Modifier.padding(4.dp))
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
    var templateGeneration by remember { mutableIntStateOf(0) }
    if (type == VaultItemType.CUSTOM_TEMPLATE) {
        LaunchedEffect(access, templateGeneration) {
            try {
                val next = access.templates.list()
                templates.forEach(ItemTemplate::clearTemplate)
                templates = next
                templateError = false
            }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { templateError = true }
        }
        DisposableEffect(access) { onDispose {
            templates.forEach(ItemTemplate::clearTemplate)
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
                if (templateError) ItemAction(Res.string.action_retry) { templateGeneration++ }
                TemplateControls(access.templates, template) {
                    template = null
                    templateGeneration++
                }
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

internal fun dateValue(date: String) = if (date.length == 10)
    runCatching { Instant.parse(date + "T00:00:00Z").toEpochMilliseconds() }.getOrNull() else null

@Composable
private fun ExpiryField(date: String, change: (String) -> Unit) {
    OutlinedTextField(date, change, singleLine = true, label = { Text(stringResource(Res.string.item_expiry)) },
        isError = date.isNotEmpty() && dateValue(date) == null,
        supportingText = {
            if (date.isNotEmpty() && dateValue(date) == null) Text(stringResource(Res.string.item_invalid_date))
        },
    )
}

@Composable
internal fun ItemDetails(
    access: VaultItemAccess,
    id: CredentialId,
    changed: () -> Unit,
    copied: (CredentialId) -> Unit,
    copySensitive: suspend (String) -> Boolean,
    currentEntry: Boolean,
    onEdit: () -> Unit,
) {
    var item by remember(id) { mutableStateOf<VaultItem?>(null) }
    var revisions by remember(id) { mutableStateOf(emptyList<String>()) }
    var failed by remember(id) { mutableStateOf(false) }
    var generation by remember(id) { mutableIntStateOf(0) }
    LaunchedEffect(id, generation, currentEntry) {
        item?.clearSensitiveValues()
        item = null
        revisions = emptyList()
        failed = false
        if (!currentEntry) return@LaunchedEffect
        try {
            revisions = access.repository.revisions(id)
            item = requireNotNull(access.repository.get(id))
            failed = false
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            item?.clearSensitiveValues()
            item = null
            failed = true
        }
    }
    DisposableEffect(id) { onDispose { item?.clearSensitiveValues() } }
    Column(
        Modifier
            .testTag("screen.vault.credential-detail")
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = dockAwareBottomPadding()),
    ) {
        if (failed) {
            Text(stringResource(Res.string.error_vault_load))
            ItemAction(Res.string.action_retry) { generation++ }
        } else if (item == null) {
            CircularProgressIndicator()
        }
        val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
        item?.let { current ->
            key(current.revision) {
                Text(current.title.toStringUnsafe(), style = MaterialTheme.typography.headlineMedium)
                Text(stringResource(current.body.type.label))
                if (LocalExpansionSession.current != null && currentEntry && lifecycle == Lifecycle.State.RESUMED) {
                    ItemFields(current, copySensitive)
                    TextButton(onEdit, Modifier.testTag("credential.edit")) {
                        Text(stringResource(Res.string.action_edit))
                    }
                }
                TypedAttachmentControls(id) { generation++ }
                DuplicateAction(access, id, copied)
                ItemHistory(access, id, revisions) { generation++ }
                ConfirmItemAction(Res.string.item_to_trash, Res.string.item_trash_notice, "credential.delete") {
                    access.trash(id)
                    changed()
                }
            }
        }
    }
}

@Composable
private fun ItemHistory(access: VaultItemAccess, id: CredentialId, revisions: List<String>, reload: () -> Unit) {
    Text(stringResource(Res.string.item_history))
    revisions.forEachIndexed { index, revision ->
        key(revision) {
            Text(stringResource(Res.string.item_revision_number, index + 1))
            ConfirmItemAction(Res.string.item_restore, Res.string.item_restore_revision) {
                access.repository.restoreRevision(id, revision).clearSensitiveValues()
                reload()
            }
        }
    }
    if (revisions.isNotEmpty()) {
        ConfirmItemAction(Res.string.credential_clear_history, Res.string.credential_clear_history_message) {
            access.repository.clearHistory(id)
            reload()
        }
    }
}

@Composable
internal fun ConfirmItemAction(
    title: StringResource,
    message: StringResource,
    tag: String? = null,
    buttonLabel: StringResource = title,
    confirmLabel: StringResource = title,
    icon: ImageVector? = null,
    destructive: Boolean = false,
    action: suspend () -> Unit,
) {
    var confirm by remember { mutableStateOf(false) }
    val triggerModifier = tag?.let { Modifier.testTag(it) } ?: Modifier
    if (icon != null) {
        EditorialActionRow(icon, stringResource(buttonLabel), { confirm = true }, triggerModifier)
    } else if (destructive) {
        OutlinedButton(
            onClick = { confirm = true },
            modifier = triggerModifier,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        ) { Text(stringResource(buttonLabel)) }
    } else {
        TextButton({ confirm = true }, triggerModifier) {
            Text(stringResource(buttonLabel))
        }
    }
    if (confirm) {
        AlertDialog(
            modifier = Modifier.projectDialogTestTags(),
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(title)) },
            text = { Text(stringResource(message)) },
            confirmButton = {
                ItemAction(confirmLabel, modifier = Modifier.testTag("dialog.confirm")) {
                    action()
                    confirm = false
                }
            },
            dismissButton = {
                TextButton({ confirm = false }) { Text(stringResource(Res.string.action_cancel)) }
            },
        )
    }
}

@Composable
internal fun DuplicateAction(
    access: VaultItemAccess,
    id: CredentialId,
    copied: (CredentialId) -> Unit,
    icon: ImageVector? = null,
) {
    ItemAction(Res.string.ui_duplicate, icon = icon) {
        val duplicate = access.repository.duplicateItem(id)
        duplicate.clearSensitiveValues()
        copied(duplicate.id)
    }
}

@Composable
internal fun TrashControls(access: VaultItemAccess, restored: () -> Unit) {
    var rows by remember { mutableStateOf(emptyList<VaultItemSummary>()) }
    var open by remember { mutableStateOf(false) }
    suspend fun reload() {
        rows = access.repository.summaries(trash = true)
    }
    ItemAction(Res.string.item_trash, icon = Icons.Default.Delete) {
        if (open) rows = emptyList()
        else {
            access.purgeExpiredTrash()
            reload()
        }
        open = !open
    }
    if (open) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EditorialBadge(rows.size.toString())
            ItemAction(Res.string.item_purge_expired, tonal = true) {
                access.purgeExpiredTrash()
                reload()
                restored()
            }
        }
        if (rows.isEmpty()) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                EditorialIconTile(Icons.Default.Delete)
                Text(stringResource(Res.string.trash_empty), Modifier.padding(start = 12.dp))
            }
        }
        rows.forEach { item ->
            key(item.id) {
                TrashItem(item, access) {
                    reload()
                    restored()
                }
            }
        }
    }
    EditorialRowDivider()
    BulkControls(open) {
        if (open) reload()
        restored()
    }
}

@Composable
private fun TrashItem(item: VaultItemSummary, access: VaultItemAccess, changed: suspend () -> Unit) {
    EditorialPanel(
        Modifier.fillMaxWidth().padding(6.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        contentPadding = PaddingValues(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            EditorialIconTile(Icons.Default.Lock, modifier = Modifier.size(36.dp))
            Column(Modifier.weight(1f)) {
                Text(item.title, style = MaterialTheme.typography.titleMedium)
                Text(
                    item.trashPurgeAt?.let { stringResource(Res.string.trash_purge_date, it.dateText()) }
                        ?: stringResource(Res.string.trash_retention),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ItemAction(Res.string.item_restore, tonal = true) {
                access.repository.restoreFromTrash(item.id).clearSensitiveValues()
                changed()
            }
            ConfirmItemAction(
                title = Res.string.ui_delete_credential_permanently,
                message = Res.string.ui_delete_credential_backup_warning,
                buttonLabel = Res.string.credential_delete_permanently_action,
                confirmLabel = Res.string.action_delete,
                destructive = true,
            ) {
                access.repository.permanentlyDelete(item.id)
                changed()
            }
        }
    }
}

@Composable
internal fun LegacyExpiryAction(access: VaultItemAccess, id: CredentialId, expiresAt: Long?, saved: () -> Unit) {
    var open by remember(id) { mutableStateOf(false) }
    EditorialActionRow(Icons.Default.Event, stringResource(Res.string.item_expiry), { open = true })
    if (open) {
        var date by remember(expiresAt) { mutableStateOf(expiresAt.dateText()) }
        AlertDialog(
            onDismissRequest = { open = false },
            text = { ExpiryField(date) { date = it } },
            confirmButton = {
                ItemAction(Res.string.action_save, date.isEmpty() || dateValue(date) != null) {
                    val expiry = if (date == expiresAt.dateText()) expiresAt else dateValue(date)
                    access.saveLegacyExpiry(id, expiry)
                    open = false
                    saved()
                }
            },
            dismissButton = { TextButton({ open = false }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
}

@Composable
private fun ItemFields(item: VaultItem, copySensitive: suspend (String) -> Boolean) {
    item.body.editableFields().filter { it.value.isNotEmpty() }.forEach { field ->
        key(field.key) { ProtectedItemField(stringResource(field.label), field.value, copySensitive) }
    }
    item.notes?.let { ProtectedItemField(stringResource(Res.string.ui_notes), it.toStringUnsafe(), copySensitive) }
    item.fields.forEach { field ->
        key(field.id) { ProtectedItemField(field.name, field.value.toStringUnsafe(), copySensitive) }
    }
}

@Composable
private fun ProtectedItemField(label: String, value: String, copySensitive: suspend (String) -> Boolean) {
    var reveal by remember { mutableStateOf(false) }
    LaunchedEffect(reveal) {
        if (reveal) {
            delay(15_000)
            reveal = false
        }
    }
    Text(label)
    TextButton({ reveal = !reveal }) {
        Text(stringResource(if (reveal) Res.string.action_hide else Res.string.action_show))
    }
    ItemAction(Res.string.action_copy) { check(copySensitive(value)) }
    if (reveal) Text(value)
}

@Composable
internal fun TypedItemEditor(access: VaultItemAccess, id: CredentialId, dismiss: () -> Unit, saved: () -> Unit) {
    var item by remember(id) { mutableStateOf<VaultItem?>(null) }
    var failed by remember(id) { mutableStateOf(false) }
    var retry by remember(id) { mutableIntStateOf(0) }
    LaunchedEffect(id, retry) {
        failed = false
        try {
            item = requireNotNull(access.repository.get(id))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    DisposableEffect(id) { onDispose { item?.clearSensitiveValues() } }
    when {
        failed -> {
            Text(stringResource(Res.string.error_vault_load))
            ItemAction(Res.string.action_retry) { retry++ }
        }
        item == null -> CircularProgressIndicator()
        else -> {
            val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
            if (lifecycle == Lifecycle.State.RESUMED) item?.let { EditItem(access, it, dismiss, saved) }
        }
    }
}

@Composable
private fun EditItem(access: VaultItemAccess, item: VaultItem, dismiss: () -> Unit, saved: () -> Unit) {
    val fields = remember(item.revision) { item.body.editableFields() }
    val values = remember(item.revision) { mutableStateMapOf<String, String>() }
    val custom = remember(item.revision) { mutableStateMapOf<String, String>() }
    val otp = koinInject<TotpService>()
    var title by remember(item.revision) { mutableStateOf(item.title.toStringUnsafe()) }
    var notes by remember(item.revision) { mutableStateOf(item.notes?.toStringUnsafe().orEmpty()) }
    var expiry by remember(item.revision) { mutableStateOf(item.expiresAt.dateText()) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(Res.string.action_edit)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            OutlinedTextField(title, { title = it }, label = { Text(stringResource(Res.string.ui_title)) })
            ItemInput(stringResource(Res.string.ui_notes), notes) { notes = it }
            ExpiryField(expiry) { expiry = it }
            fields.forEach { field ->
                ItemInput(stringResource(field.label), values[field.key] ?: field.value) { values[field.key] = it }
            }
            item.fields.forEach { field ->
                val id = field.id.value
                ItemInput(field.name, custom[id] ?: field.value.toStringUnsafe()) { custom[id] = it }
            }
        }
    }, confirmButton = {
        ItemAction(Res.string.action_save, title.isNotBlank() && (expiry.isEmpty() || dateValue(expiry) != null)) {
            saveItemEdits(access, item, ItemEdits(title, notes, expiry, values, custom), otp)
            saved()
        }
    }, dismissButton = { TextButton(dismiss) { Text(stringResource(Res.string.action_cancel)) } })
}

private class ItemEdits(
    val title: String,
    val notes: String,
    val expiry: String,
    val values: Map<String, String>,
    val custom: Map<String, String>,
)

private suspend fun saveItemEdits(access: VaultItemAccess, item: VaultItem, edits: ItemEdits, otp: TotpService) {
    val draft = requireNotNull(access.repository.get(item.id))
    try {
        check(draft.revision == item.revision)
        val body = draft.body.withEditedFields(edits.values, otp)
        val title = SensitiveText.from(edits.title)
        val notes = edits.notes.takeIf(String::isNotEmpty)?.let(SensitiveText::from)
        val fields = draft.fields.map { field ->
            edits.custom[field.id.value]?.let { field.copy(value = SensitiveText.from(it)) } ?: field
        }
        val expiry = if (edits.expiry == item.expiresAt.dateText()) item.expiresAt else dateValue(edits.expiry)
        val changed = draft.copy(title = title, notes = notes, body = body, fields = fields, expiresAt = expiry)
        try {
            access.repository.update(changed)
        } finally {
            changed.clearSensitiveValues()
        }
    } finally {
        draft.clearSensitiveValues()
    }
}

@Composable
private fun ItemInput(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, label = { Text(label) }, visualTransformation = PasswordVisualTransformation())
}

private fun Long?.dateText(): String = this?.let {
    Instant.fromEpochMilliseconds(it).toString().substringBefore('T')
}.orEmpty()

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
    val secrets = templateValues.filterValues(String::isNotEmpty).mapValues { SensitiveText.from(it.value) }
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
