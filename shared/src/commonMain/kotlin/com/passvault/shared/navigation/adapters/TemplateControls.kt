@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.passvault.core.designsystem.components.PassVaultAdaptiveDropDown
import io.github.apdelrahman1911.nativecmpkit.ui.ExperimentalNativeCmpKitUiApi
import io.github.apdelrahman1911.nativecmpkit.ui.dropdown.AdaptiveDropDownItem
import io.github.apdelrahman1911.nativecmpkit.ui.uikit.UIKitImage
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.passvault.core.database.item.TemplateRepository
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.item.ItemTemplate
import com.passvault.core.domain.item.TemplateFieldDefinition
import com.passvault.core.domain.item.TemplateFieldKind
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.SensitiveText
import kotlin.uuid.Uuid
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun TemplateControls(repository: TemplateRepository, selected: ItemTemplate?, reload: () -> Unit) {
    var editing by remember { mutableStateOf(false) }
    var original by remember { mutableStateOf<ItemTemplate?>(null) }
    TextButton({ original = null; editing = true }) { Text(stringResource(Res.string.item_new_template)) }
    if (selected != null) {
        TextButton({ original = selected; editing = true }) { Text(stringResource(Res.string.item_edit_template)) }
        ConfirmItemAction(Res.string.item_delete_template, Res.string.item_delete_template_notice) {
            repository.delete(selected)
            reload()
        }
    }
    if (editing) TemplateEditor(repository, original, { editing = false }) {
        editing = false
        reload()
    }
}

@Composable
private fun TemplateEditor(
    repository: TemplateRepository,
    original: ItemTemplate?,
    dismiss: () -> Unit,
    saved: () -> Unit,
) {
    var name by remember(original) { mutableStateOf(original?.name?.toStringUnsafe().orEmpty()) }
    val fields = remember(original) {
        mutableStateListOf<TemplateInput>().apply {
            original?.fields?.mapTo(this) {
                TemplateInput(it.id, it.label.toStringUnsafe(), it.kind, it.required, it.hidden)
            }
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = {
            val title = if (original == null) Res.string.item_new_template else Res.string.item_edit_template
            Text(stringResource(title))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(name, { name = it }, label = { Text(stringResource(Res.string.ui_title)) })
                fields.forEach { field ->
                    key(field.id) { TemplateFieldEditor(field) { fields.remove(field) } }
                }
                TextButton({ fields += TemplateInput(Uuid.random().toString()) }) {
                    Text(stringResource(Res.string.action_add))
                }
            }
        },
        confirmButton = {
            ItemAction(Res.string.action_save, name.isNotBlank() && fields.all { it.label.isNotBlank() }) {
                val draft = ItemTemplate(
                    original?.id.orEmpty(), original?.revision.orEmpty(), SensitiveText.from(name),
                    original?.baseType ?: VaultItemType.CUSTOM_TEMPLATE,
                    fields.map(TemplateInput::definition), original?.createdAt ?: 0L, original?.updatedAt ?: 0L,
                )
                try {
                    if (original == null) repository.create(draft) else repository.edit(draft)
                    saved()
                } finally {
                    draft.clearTemplate()
                }
            }
        },
        dismissButton = { TextButton(dismiss) { Text(stringResource(Res.string.action_cancel)) } },
    )
}

@OptIn(ExperimentalNativeCmpKitUiApi::class)
@Composable
private fun TemplateFieldEditor(field: TemplateInput, remove: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val iosItems = TemplateFieldKind.entries.map { kind ->
        AdaptiveDropDownItem(
            title = stringResource(kind.label),
            iosIcon = if (field.kind == kind) UIKitImage.SystemName("checkmark") else null,
            onClick = {
                field.kind = kind
                menu = false
            },
        )
    }
    OutlinedTextField(
        field.label, { field.label = it }, label = { Text(stringResource(Res.string.item_template_field_name)) },
    )
    Box {
        TextButton({ menu = true }) { Text(stringResource(field.kind.label)) }
        PassVaultAdaptiveDropDown(
            expanded = menu,
            onDismissRequest = { menu = false },
            iosItems = iosItems,
        ) {
            TemplateFieldKind.entries.forEach { kind ->
                DropdownMenuItem({ Text(stringResource(kind.label)) }, { field.kind = kind; menu = false })
            }
        }
    }
    Text(stringResource(Res.string.item_template_required))
    Checkbox(field.required, { field.required = it })
    TextButton(remove) { Text(stringResource(Res.string.ui_remove)) }
}

private class TemplateInput(
    val id: String,
    label: String = "",
    kind: TemplateFieldKind = TemplateFieldKind.TEXT,
    required: Boolean = false,
    private val hidden: Boolean = false,
) {
    var label by mutableStateOf(label)
    var kind by mutableStateOf(kind)
    var required by mutableStateOf(required)

    fun definition() = TemplateFieldDefinition(id, SensitiveText.from(label), kind, hidden, required)
}

private val TemplateFieldKind.label get() = when (this) {
    TemplateFieldKind.TEXT -> Res.string.item_text
    TemplateFieldKind.SECRET -> Res.string.item_template_secret
    TemplateFieldKind.DATE -> Res.string.item_template_date
    TemplateFieldKind.INTEGER -> Res.string.item_template_integer
    TemplateFieldKind.URL -> Res.string.ui_website_url
    TemplateFieldKind.BOOLEAN -> Res.string.item_template_boolean
}

internal fun ItemTemplate.clearTemplate() {
    name.clear()
    fields.forEach { it.label.clear() }
}
