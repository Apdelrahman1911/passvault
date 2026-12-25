package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import io.github.nativra.ui.progress.AdaptiveCircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.EditorialIconTile
import com.passvault.core.designsystem.components.EditorialPageHeader
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.EditorialStatusBanner
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.item.ItemTemplate
import com.passvault.core.domain.item.TemplateFieldKind
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.FolderId
import com.passvault.core.otp.TotpService
import com.passvault.shared.di.VaultItemAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

private class Form(val type: VaultItemType, val item: VaultItem? = null) {
    val fields = (item?.body?.editableFields() ?: type.formFields()).orderedFor(type)
    val changes = mutableStateMapOf<String, String>()
    val custom = mutableStateMapOf<String, String>()
    var title by mutableStateOf(item?.title?.toStringUnsafe().orEmpty())
    var notes by mutableStateOf(item?.notes?.toStringUnsafe().orEmpty())
    var expiry by mutableStateOf(item?.expiresAt.dateText())
    var template by mutableStateOf<ItemTemplate?>(null)
    var busy by mutableStateOf(false)
    val valid: Boolean
        get() = title.isNotBlank() && (expiry.isEmpty() || dateValue(expiry) != null) &&
            fields.all { it.valid(changes[it.key] ?: it.value) } && !fields.conflictingKeys(changes)
}

@Composable
internal fun TypedCreateScreen(
    access: VaultItemAccess,
    type: VaultItemType,
    folder: String?,
    select: (VaultItemType) -> Unit,
    onBack: () -> Unit,
    created: (CredentialId) -> Unit,
) {
    val form = remember(type) { Form(type) }
    val fileCreator = LocalExpansionBindings.current.createEncryptedFile
    val otp = koinInject<TotpService>()
    val available = when (type) {
        VaultItemType.ENCRYPTED_FILE -> fileCreator != null
        VaultItemType.CUSTOM_TEMPLATE -> form.template != null
        else -> true
    }
    FormPage(form, onBack, available, selector = { ItemTypeSelector(type, !form.busy, select) }, extra = {
        if (type == VaultItemType.CUSTOM_TEMPLATE) TemplatePanel(access, form)
        if (type == VaultItemType.ENCRYPTED_FILE) {
            EditorialStatusBanner(
                Icons.Default.Info, stringResource(if (available) type.label else Res.string.exp_unavailable),
                stringResource(Res.string.typed_file),
            )
        }
    }) {
        val expiry = dateValue(form.expiry)
        if (type == VaultItemType.ENCRYPTED_FILE) {
            requireNotNull(fileCreator)(form.title, folder?.let(::FolderId), expiry)?.let(created)
        } else {
            val draft = ItemDraft(form.title, folder, expiry, type, form.changes.formEdits(), form.notes)
            draft.save(otp, access, form.template, form.custom.toMap(), created)
        }
    }
}

@Composable
internal fun EditItem(access: VaultItemAccess, item: VaultItem, dismiss: () -> Unit, saved: () -> Unit) {
    val form = remember(item) { Form(item.body.type, item) }
    val otp = koinInject<TotpService>()
    FormPage(form, dismiss, true, extra = {
        if (item.fields.isNotEmpty()) TypedSection(stringResource(Res.string.ui_custom_fields)) {
            item.fields.forEach { field ->
                val id = field.id.value
                TypedInput(field.name, form.custom[id] ?: field.value.toStringUnsafe(), field.isSecret) {
                    form.custom[id] = it
                }
            }
        }
    }) {
        val edits = ItemEdits(form.title, form.notes, form.expiry, form.changes.formEdits(), form.custom.toMap())
        saveItemEdits(access, item, edits, otp)
        saved()
    }
}

@Composable
private fun FormPage(
    form: Form,
    back: () -> Unit,
    available: Boolean,
    selector: @Composable () -> Unit = {},
    extra: @Composable () -> Unit,
    save: suspend () -> Unit,
) {
    val creating = form.item == null
    val tag = if (creating) "screen.vault.credential-create" else "screen.vault.credential-edit"
    val feedback = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val error = stringResource(Res.string.error_credential_invalid_data)
    val enabled = available && form.valid && !form.busy
    val submit: () -> Unit = {
        if (!form.busy) {
            form.busy = true
            scope.launch {
                try {
                    save()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    launch { feedback.showSnackbar(error) }
                } finally {
                    form.busy = false
                }
            }
        }
    }
    TypedPage(tag, back, feedback, actions = {
        if (form.busy) AdaptiveCircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        TextButton(submit, Modifier.testTag("credential.save"), enabled = enabled) {
            Text(stringResource(Res.string.action_save))
        }
    }) {
        EditorialPageHeader(
            stringResource(Res.string.ui_encrypted_vault),
            stringResource(if (creating) Res.string.typed_add else Res.string.typed_edit),
        ) { EditorialIconTile(form.type.tile) }
        selector()
        EditorialPanel(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
        ) {
            TypedInput(stringResource(Res.string.ui_title), form.title, false) { form.title = it }
        }
        PayloadInputs(form.type, form.fields, form.changes)
        extra()
        FormMetadata(form)
        if (creating && form.type == VaultItemType.ENCRYPTED_FILE) {
            Button(submit, Modifier.fillMaxWidth(), enabled = enabled) { Text(stringResource(Res.string.typed_pick)) }
        }
    }
}

@Composable
private fun FormMetadata(form: Form) {
    val notes = form.item != null || form.type !in listOf(
        VaultItemType.SECURE_NOTE, VaultItemType.ENCRYPTED_FILE, VaultItemType.CUSTOM_TEMPLATE,
    )
    TypedSection(stringResource(if (notes) Res.string.typed_extra else Res.string.typed_expiry)) {
        if (notes) TypedInput(stringResource(Res.string.ui_notes), form.notes, false, 3) { form.notes = it }
        ExpiryField(form.expiry) { form.expiry = it }
    }
}

@Composable
private fun TemplatePanel(access: VaultItemAccess, form: Form) {
    var templates by remember { mutableStateOf(emptyList<ItemTemplate>()) }
    var error by remember { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    LaunchedEffect(access, generation) {
        try {
            val next = access.templates.list()
            templates.forEach(ItemTemplate::clearTemplate)
            templates = next
            error = false
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            error = true
        }
    }
    DisposableEffect(access) { onDispose { templates.forEach(ItemTemplate::clearTemplate) } }
    TypedSection(stringResource(form.type.label)) {
        if (error) ItemAction(Res.string.action_retry) { generation++ }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            templates.forEach { option ->
                FilterChip(form.template == option, {
                    if (form.template != option) form.custom.clear()
                    form.template = option
                }, { Text(option.name.toStringUnsafe()) })
            }
        }
        TemplateControls(access.templates, form.template) {
            form.template = null
            form.custom.clear()
            generation++
        }
    }
    form.template?.let { template ->
        key(template.id, template.revision) {
            TypedSection(stringResource(Res.string.ui_custom_fields)) {
                template.fields.forEach { field ->
                    val label = field.label.toStringUnsafe() + if (field.required) " *" else ""
                    val secret = field.hidden || field.kind == TemplateFieldKind.SECRET
                    TypedInput(label, form.custom[field.id].orEmpty(), secret) {
                        form.custom[field.id] = it
                    }
                }
            }
        }
    }
}
