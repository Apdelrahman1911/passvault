package com.passvault.feature.credential.ui.components

import com.passvault.core.designsystem.platform.projectDialogTestTags
import androidx.compose.ui.platform.testTag
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.stringResource

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import io.github.nativra.ui.button.AdaptiveIconButton
import io.github.nativra.ui.toggle.AdaptiveSwitch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.domain.model.CustomField
import com.passvault.core.domain.model.CustomFieldId
import com.passvault.core.domain.model.takeCodePoints

@Composable
fun CustomFieldsEditor(
    fields: List<CustomField>,
    onAdd: (name: String, value: String, isSecret: Boolean) -> Unit,
    onRemove: (CustomFieldId) -> Unit,
    onUpdate: (CustomFieldId, name: String, value: String, isSecret: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showAddDialog by remember { mutableStateOf(false) }

    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(Res.string.ui_custom_fields),
                style = MaterialTheme.typography.titleSmall
            )

            TextButton(
                modifier = Modifier.testTag("credential.custom.add"),
                onClick = { showAddDialog = true },
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(stringResource(Res.string.action_add))
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        fields.forEach { field ->
            CustomFieldItem(
                field = field,
                onUpdate = { name, value, isSecret ->
                    onUpdate(field.id, name, value, isSecret)
                },
                onRemove = { onRemove(field.id) },
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    if (showAddDialog) {
        AddCustomFieldDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { name, value, isSecret ->
                onAdd(name, value, isSecret)
                showAddDialog = false
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CustomFieldItem(
    field: CustomField,
    onUpdate: (name: String, value: String, isSecret: Boolean) -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var draft by remember(field.id) { mutableStateOf<CustomFieldDraft?>(null) }
    var original by remember(field.id) { mutableStateOf<CustomFieldDraft?>(null) }
    val currentDraft = draft
    if (currentDraft == null) {
        CustomFieldDisplayCard(
            field = field,
            onEdit = {
                val snapshot = CustomFieldDraft(
                    name = field.name,
                    value = field.value.toStringUnsafe(),
                    isSecret = field.isSecret,
                )
                original = snapshot
                draft = snapshot
            },
            onRemove = onRemove,
            modifier = modifier,
        )
    } else {
        CustomFieldEditCard(
            draft = currentDraft,
            onDraftChange = { updated ->
                draft = updated
                onUpdate(updated.name, updated.value, updated.isSecret)
            },
            onCancel = {
                original?.let { onUpdate(it.name, it.value, it.isSecret) }
                original = null
                draft = null
            },
            onSave = {
                onUpdate(currentDraft.name, currentDraft.value, currentDraft.isSecret)
                original = null
                draft = null
            },
            modifier = modifier,
        )
    }
}

@Composable
private fun CustomFieldEditCard(
    draft: CustomFieldDraft,
    onDraftChange: (CustomFieldDraft) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier,
) {
    Card(modifier = modifier) {
        Column(modifier = Modifier.padding(16.dp)) {
            CustomFieldNameInput(draft, onDraftChange)
            Spacer(modifier = Modifier.height(8.dp))
            CustomFieldValueInput(draft, onDraftChange)
            Spacer(modifier = Modifier.height(8.dp))
            CustomFieldEditFooter(
                draft = draft,
                onDraftChange = onDraftChange,
                onCancel = onCancel,
                onSave = onSave,
            )
        }
    }
}

@Composable
private fun CustomFieldNameInput(
    draft: CustomFieldDraft,
    onDraftChange: (CustomFieldDraft) -> Unit,
) {
    OutlinedTextField(
        value = draft.name,
        onValueChange = {
            onDraftChange(draft.copy(name = it.takeCodePoints(MAX_CUSTOM_FIELD_NAME_LENGTH)))
        },
        label = { Text(stringResource(Res.string.ui_field_name)) },
        singleLine = true,
        modifier = Modifier.testTag("credential.custom.name").fillMaxWidth(),
    )
}

@Composable
private fun CustomFieldValueInput(
    draft: CustomFieldDraft,
    onDraftChange: (CustomFieldDraft) -> Unit,
) {
    val onValueChange: (String) -> Unit = {
        onDraftChange(draft.copy(value = it.takeCodePoints(MAX_CUSTOM_FIELD_VALUE_LENGTH)))
    }
    if (draft.isSecret) {
        SecureTextField(
            revealModifier = Modifier.testTag("credential.reveal"),
            value = draft.value,
            onValueChange = onValueChange,
            label = stringResource(Res.string.ui_value),
            modifier = Modifier.testTag("credential.custom.value").fillMaxWidth(),
        )
    } else {
        OutlinedTextField(
            value = draft.value,
            onValueChange = onValueChange,
            label = { Text(stringResource(Res.string.ui_value)) },
            singleLine = true,
            modifier = Modifier.testTag("credential.custom.value").fillMaxWidth(),
        )
    }
}

@Composable
private fun CustomFieldEditFooter(
    draft: CustomFieldDraft,
    onDraftChange: (CustomFieldDraft) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .testTag("credential.custom.type").toggleable(
                    value = draft.isSecret,
                    role = Role.Switch,
                    onValueChange = { onDraftChange(draft.copy(isSecret = it)) },
                ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AdaptiveSwitch(checked = draft.isSecret, onCheckedChange = null)
            Text(stringResource(Res.string.ui_secret_field))
        }
        Row {
            AdaptiveIconButton(modifier = Modifier.testTag("dialog.cancel"), onClick = onCancel) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(Res.string.action_cancel),
                )
            }
            AdaptiveIconButton(
                modifier = Modifier.testTag("credential.custom.save"),
                onClick = onSave,
                enabled = draft.name.isNotBlank(),
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = stringResource(Res.string.action_save),
                )
            }
        }
    }
}

@Composable
private fun CustomFieldDisplayCard(
    field: CustomField,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier,
) {
    Card(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CustomFieldDisplayValue(field, Modifier.weight(1f))
            Row {
                AdaptiveIconButton(modifier = Modifier.testTag("credential.custom.edit"), onClick = onEdit) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = stringResource(Res.string.action_edit),
                    )
                }
                AdaptiveIconButton(modifier = Modifier.testTag("credential.custom.remove"), onClick = onRemove) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = stringResource(Res.string.ui_remove),
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomFieldDisplayValue(field: CustomField, modifier: Modifier) {
    Column(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = field.name,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (field.isSecret) {
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = stringResource(Res.string.ui_secret),
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        val displayValue = if (field.isSecret) {
            "\u2022".repeat(HIDDEN_VALUE_BULLET_COUNT)
        } else {
            field.value.toStringUnsafe()
        }
        val hiddenDescription = stringResource(Res.string.secure_field_password_hidden)
        Text(
            text = displayValue,
            style = MaterialTheme.typography.bodyMedium,
            modifier = if (field.isSecret) {
                Modifier.clearAndSetSemantics { contentDescription = hiddenDescription }
            } else {
                Modifier
            },
        )
    }
}

private data class CustomFieldDraft(
    val name: String,
    val value: String,
    val isSecret: Boolean,
) {
    override fun toString() = "CustomFieldDraft([REDACTED])"
}

@Composable
private fun AddCustomFieldDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, value: String, isSecret: Boolean) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var value by remember { mutableStateOf("") }
    var isSecret by remember { mutableStateOf(false) }
    val dismiss = {
        name = ""
        value = ""
        isSecret = false
        onDismiss()
    }

    AlertDialog(
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 16.dp)
            .projectDialogTestTags()
            .testTag("dialog.addField"),
        onDismissRequest = dismiss,
        title = { Text(stringResource(Res.string.ui_add_custom_field)) },
        text = {
            AddCustomFieldFields(
                name = name,
                value = value,
                isSecret = isSecret,
                onNameChange = { name = it.takeCodePoints(MAX_CUSTOM_FIELD_NAME_LENGTH) },
                onValueChange = { value = it.takeCodePoints(MAX_CUSTOM_FIELD_VALUE_LENGTH) },
                onSecretChange = { isSecret = it },
            )
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.confirm"),
                onClick = {
                    onConfirm(name, value, isSecret)
                    name = ""
                    value = ""
                },
                enabled = name.isNotBlank()
            ) {
                Text(stringResource(Res.string.action_add))
            }
        },
        dismissButton = {
            TextButton(modifier = Modifier.testTag("dialog.cancel"), onClick = dismiss) {
                Text(stringResource(Res.string.action_cancel))
            }
        }
    )
}

@Composable
private fun AddCustomFieldFields(
    name: String,
    value: String,
    isSecret: Boolean,
    onNameChange: (String) -> Unit,
    onValueChange: (String) -> Unit,
    onSecretChange: (Boolean) -> Unit,
) {
    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
        OutlinedTextField(
            value = name,
            onValueChange = onNameChange,
            label = { Text(stringResource(Res.string.ui_field_name)) },
            placeholder = { Text(stringResource(Res.string.ui_e_g_account_number)) },
            singleLine = true,
            modifier = Modifier.testTag("credential.custom.name").fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(16.dp))
        if (isSecret) {
            SecureTextField(
                revealModifier = Modifier.testTag("credential.reveal"),
                value = value,
                onValueChange = onValueChange,
                label = stringResource(Res.string.ui_value),
                modifier = Modifier.testTag("credential.custom.value").fillMaxWidth(),
            )
        } else {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                label = { Text(stringResource(Res.string.ui_value)) },
                singleLine = true,
                modifier = Modifier.testTag("credential.custom.value").fillMaxWidth(),
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("credential.custom.type").toggleable(
                    value = isSecret,
                    role = Role.Switch,
                    onValueChange = onSecretChange,
                )
                .padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(Res.string.ui_secret_field_masked),
                modifier = Modifier.weight(1f),
            )
            AdaptiveSwitch(checked = isSecret, onCheckedChange = null)
        }
    }
}

private const val MAX_CUSTOM_FIELD_NAME_LENGTH = 200
private const val MAX_CUSTOM_FIELD_VALUE_LENGTH = 20_000
private const val HIDDEN_VALUE_BULLET_COUNT = 12
