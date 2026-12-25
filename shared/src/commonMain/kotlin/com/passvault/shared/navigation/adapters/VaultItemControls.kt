package com.passvault.shared.navigation.adapters

import com.passvault.core.database.item.VaultItemSummary
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Delete
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.toggleable
import com.passvault.core.designsystem.components.EditorialRowDivider
import com.passvault.core.designsystem.components.EditorialBadge
import com.passvault.core.designsystem.components.EditorialIconTile
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.PassVaultAdaptiveSheetDialog
import com.passvault.core.designsystem.components.PassVaultCompactDatePicker
import com.passvault.core.designsystem.components.passVaultSwitchColors
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import io.github.nativra.ui.button.AdaptiveIconButton
import io.github.nativra.ui.dialog.AdaptiveAlertDialog
import io.github.nativra.ui.dialog.uikit.AlertDialogIosActionStyle
import io.github.nativra.ui.progress.AdaptiveCircularProgressIndicator
import io.github.nativra.ui.toggle.AdaptiveSwitch
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Event
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.passvault.core.designsystem.components.EditorialActionRow
import androidx.compose.ui.platform.testTag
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
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Instant
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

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
            if (busy) AdaptiveCircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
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
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (tonal) {
            FilledTonalButton(
                onClick = click, enabled = enabled && !busy, modifier = modifier,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) { Text(stringResource(label)) }
        } else {
            TextButton(modifier = modifier, enabled = enabled && !busy, onClick = click) {
                Text(stringResource(label))
            }
        }
        if (busy) AdaptiveCircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        if (failed) {
            Text(
                stringResource(Res.string.error_credential_invalid_data),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

internal fun dateValue(date: String) = if (date.length == 10)
    runCatching { Instant.parse(date + "T00:00:00Z").toEpochMilliseconds() }.getOrNull() else null

private const val MILLIS_PER_DAY = 86_400_000L
private const val DEFAULT_EXPIRY_OFFSET_DAYS = 90L

private fun defaultExpiryUtcMillis(): Long {
    val todayDay = Clock.System.now().toEpochMilliseconds() / MILLIS_PER_DAY
    return (todayDay + DEFAULT_EXPIRY_OFFSET_DAYS) * MILLIS_PER_DAY
}

@Composable
internal fun ExpiryField(date: String, change: (String) -> Unit) {
    val hasExpiry = date.isNotEmpty()
    val selectedMillis = dateValue(date) ?: defaultExpiryUtcMillis()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ExpiryToggleRow(
            checked = hasExpiry,
            onToggle = { enabled ->
                change(
                    if (enabled) {
                        Instant.fromEpochMilliseconds(defaultExpiryUtcMillis()).toString().take(10)
                    } else {
                        ""
                    },
                )
            },
        )
        if (hasExpiry) {
            EditorialRowDivider()
            ExpiryDatePickerRow(
                selectedMillis = selectedMillis,
                onDateSelected = { picked ->
                    val formatted = Instant.fromEpochMilliseconds(picked).toString().take(10)
                    if (formatted != date) change(formatted)
                },
            )
        }
    }
}

@Composable
private fun ExpiryToggleRow(checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .testTag("typed.expiry.toggle")
            .toggleable(value = checked, role = Role.Switch, onValueChange = onToggle),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(Res.string.item_expiry_toggle),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        AdaptiveSwitch(
            checked = checked,
            onCheckedChange = null,
            colors = passVaultSwitchColors(),
        )
    }
}

@Composable
private fun ExpiryDatePickerRow(selectedMillis: Long, onDateSelected: (Long) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(Res.string.item_expiry_date),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        PassVaultCompactDatePicker(
            selectedDateMillis = selectedMillis,
            onDateSelected = onDateSelected,
            placeholder = stringResource(Res.string.item_expiry_date),
            confirmText = stringResource(Res.string.ui_ok),
            dismissText = stringResource(Res.string.action_cancel),
        )
    }
}

@Composable
internal fun ItemDetails(
    access: VaultItemAccess,
    id: CredentialId,
    changed: () -> Unit,
    copied: (CredentialId) -> Unit,
    copySensitive: suspend (String) -> Boolean,
    currentEntry: Boolean,
    onBack: () -> Unit,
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
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active = currentEntry && LocalExpansionSession.current != null && lifecycle == Lifecycle.State.RESUMED
    val feedback = remember(id) { androidx.compose.material3.SnackbarHostState() }
    val trash: suspend () -> Unit = { access.trash(id); changed() }
    TypedPage("screen.vault.credential-detail", onBack, feedback, actions = {
        if (active && item != null) DetailActions(onEdit, trash)
    }) {
        if (failed) {
            Text(stringResource(Res.string.error_vault_load))
            ItemAction(Res.string.action_retry) { generation++ }
        } else if (item == null) {
            AdaptiveCircularProgressIndicator()
        } else if (active) {
            item?.let { current ->
                key(id, current.revision) {
                    TypedDetails(current, feedback, copySensitive)
                    TypedAttachmentControls(id) { generation++ }
                    if (revisions.isNotEmpty()) ItemHistory(access, id, revisions) { generation++ }
                    ItemActions(access, id, copied, trash)
                }
            }
        }
    }
}

@Composable
private fun ItemHistory(access: VaultItemAccess, id: CredentialId, revisions: List<String>, reload: () -> Unit) {
    TypedSection(stringResource(Res.string.item_history)) {
        revisions.forEachIndexed { index, revision ->
            key(revision) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(Res.string.item_revision_number, index + 1), Modifier.weight(1f))
                    ConfirmItemAction(Res.string.item_restore, Res.string.item_restore_revision) {
                        access.repository.restoreRevision(id, revision).clearSensitiveValues()
                        reload()
                    }
                }
                EditorialRowDivider()
            }
        }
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
    compact: Boolean = false,
    action: suspend () -> Unit,
) {
    var confirm by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    val actionScope = rememberCoroutineScope()
    val triggerModifier = tag?.let { Modifier.testTag(it) } ?: Modifier
    ConfirmItemTrigger(
        buttonLabel = buttonLabel,
        icon = icon,
        destructive = destructive,
        compact = compact,
        enabled = !running,
        modifier = triggerModifier,
        onClick = { if (!running) confirm = true },
    )
    if (confirm) {
        ConfirmItemDialog(
            title = title,
            message = message,
            confirmLabel = confirmLabel,
            destructive = destructive,
            onDismiss = { confirm = false },
            onIosConfirm = {
                if (running) return@ConfirmItemDialog
                confirm = false
                running = true
                actionScope.launch {
                    try {
                        action()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // Managed by the caller's state/refresh flow.
                    } finally {
                        running = false
                    }
                }
            },
            action = {
                action()
                confirm = false
            },
        )
    }
}

@Composable
private fun ConfirmItemTrigger(
    buttonLabel: StringResource,
    icon: ImageVector?,
    destructive: Boolean,
    compact: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    when {
        compact && icon != null -> AdaptiveIconButton(onClick, modifier) {
            androidx.compose.material3.Icon(icon, stringResource(buttonLabel), tint = MaterialTheme.colorScheme.error)
        }
        icon != null -> EditorialActionRow(
            icon,
            stringResource(buttonLabel),
            onClick,
            modifier,
            destructive = destructive,
        )
        destructive -> OutlinedButton(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        ) { Text(stringResource(buttonLabel)) }
        else -> TextButton(onClick, modifier, enabled = enabled) {
            Text(stringResource(buttonLabel))
        }
    }
}

@Composable
private fun ConfirmItemDialog(
    title: StringResource,
    message: StringResource,
    confirmLabel: StringResource,
    destructive: Boolean,
    onDismiss: () -> Unit,
    onIosConfirm: () -> Unit,
    action: suspend () -> Unit,
) {
    val cancelLabel = stringResource(Res.string.action_cancel)
    AdaptiveAlertDialog(
        onConfirm = onIosConfirm,
        onDismiss = onDismiss,
        confirmText = stringResource(confirmLabel),
        dismissText = cancelLabel,
        title = stringResource(title),
        text = stringResource(message),
        iosConfirmButtonStyle = if (destructive) {
            AlertDialogIosActionStyle.Destructive
        } else {
            AlertDialogIosActionStyle.Default
        },
        iosDismissButtonStyle = AlertDialogIosActionStyle.Cancel,
        modifier = Modifier.projectDialogTestTags(),
        materialConfirmButton = {
            ItemAction(confirmLabel, modifier = Modifier.testTag("dialog.confirm"), onClick = action)
        },
        materialDismissButton = {
            TextButton(onDismiss) { Text(cancelLabel) }
        },
    )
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
        PassVaultAdaptiveSheetDialog(
            onDismissRequest = { open = false },
            title = stringResource(Res.string.typed_expiry),
            confirmAction = {
                ItemAction(Res.string.action_save, date.isEmpty() || dateValue(date) != null) {
                    val expiry = if (date == expiresAt.dateText()) expiresAt else dateValue(date)
                    access.saveLegacyExpiry(id, expiry)
                    open = false
                    saved()
                }
            },
            dismissAction = {
                TextButton({ open = false }) { Text(stringResource(Res.string.action_cancel)) }
            },
        ) {
            ExpiryField(date) { date = it }
        }
    }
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
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(stringResource(Res.string.error_vault_load))
                ItemAction(Res.string.action_retry) { retry++ }
                TextButton(onClick = dismiss) { Text(stringResource(Res.string.action_back)) }
            }
        }
        item == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            AdaptiveCircularProgressIndicator()
        }
        else -> {
            val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
            if (lifecycle == Lifecycle.State.RESUMED) item?.let { EditItem(access, it, dismiss, saved) }
        }
    }
}

internal class ItemEdits(
    val title: String,
    val notes: String,
    val expiry: String,
    val values: Map<String, String>,
    val custom: Map<String, String>,
)

internal suspend fun saveItemEdits(access: VaultItemAccess, item: VaultItem, edits: ItemEdits, otp: TotpService) {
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
            access.repository.update(changed).clearSensitiveValues()
        } finally {
            changed.clearSensitiveValues()
        }
    } finally {
        draft.clearSensitiveValues()
    }
}

internal class ItemDraft(
    val title: String,
    val folder: String?,
    val expiresAt: Long?,
    val type: VaultItemType,
    val values: Map<String, String>,
    val notes: String,
)

internal suspend fun ItemDraft.save(
    otp: TotpService,
    access: VaultItemAccess,
    selectedTemplate: ItemTemplate?,
    templateValues: Map<String, String>,
    created: (CredentialId) -> Unit,
) {
    val secrets = templateValues.filterValues(String::isNotEmpty).mapValues { SensitiveText.from(it.value) }
    try {
        val customFields = selectedTemplate?.instantiateFields(secrets).orEmpty()
        val body = selectedTemplate?.instantiate() ?: type.formPayload(values, otp)
        val item = VaultItem(
            CredentialId(""), "", SensitiveText.from(title), body,
            notes = notes.takeIf(String::isNotEmpty)?.let(SensitiveText::from),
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
