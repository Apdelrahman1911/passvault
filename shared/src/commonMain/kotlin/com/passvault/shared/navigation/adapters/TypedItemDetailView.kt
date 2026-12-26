package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import io.github.nativra.ui.button.AdaptiveIconButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.EditorialBadge
import com.passvault.core.designsystem.components.EditorialIconTile
import com.passvault.core.designsystem.components.EditorialNavigationGroup
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.EditorialRowDivider
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.CredentialId
import com.passvault.shared.di.VaultItemAccess
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun DetailActions(edit: () -> Unit, trash: suspend () -> Unit) {
    AdaptiveIconButton(edit, Modifier.testTag("credential.edit")) {
        Icon(Icons.Default.Edit, stringResource(Res.string.action_edit))
    }
    Spacer(Modifier.width(8.dp))
    ConfirmItemAction(
        Res.string.item_to_trash, Res.string.item_trash_notice, "credential.delete",
        icon = Icons.Default.Delete, compact = true, action = trash,
    )
    Spacer(Modifier.width(4.dp))
}

@Composable
internal fun ItemActions(
    access: VaultItemAccess,
    id: CredentialId,
    copied: (CredentialId) -> Unit,
    trash: suspend () -> Unit,
) {
    EditorialNavigationGroup(title = stringResource(Res.string.ui_item_actions)) {
        DuplicateAction(access, id, copied, Icons.Default.ContentCopy)
        EditorialRowDivider()
        ConfirmItemAction(
            Res.string.item_to_trash, Res.string.item_trash_notice,
            icon = Icons.Default.Delete, destructive = true, action = trash,
        )
    }
}

@Composable
internal fun TypedDetails(item: VaultItem, feedback: SnackbarHostState, copySensitive: suspend (String) -> Boolean) {
    val scope = rememberCoroutineScope()
    val success = stringResource(Res.string.workspace_copied)
    val failure = stringResource(Res.string.error_credential_copy)
    val copy: (String) -> Unit = { value ->
        scope.launch {
            val message = if (copySensitive(value)) success else failure
            feedback.currentSnackbarData?.dismiss()
            feedback.showSnackbar(message)
        }
    }
    val type = item.body.type
    val fields = remember(item) { item.body.editableFields().orderedFor(type).filter { it.value.isNotEmpty() } }
    ItemHero(item)
    if (fields.isNotEmpty()) {
        TypedSection(stringResource(type.section)) {
            fields.forEachIndexed { index, field ->
                if (index > 0) EditorialRowDivider()
                key(field.key) {
                    DetailValue(
                        stringResource(field.formLabel(type)), field.readableValue(), field.masked,
                        badge = field.key == "security" || field.key == "hidden",
                        mono = field.masked || field.key in listOf("publicKey", "chainPem"),
                        copy = copy,
                    )
                }
            }
        }
    }
    item.notes?.let {
        EditorialPanel(Modifier.fillMaxWidth()) {
            DetailValue(stringResource(Res.string.ui_notes), it.toStringUnsafe(), false, copy = copy)
        }
    }
    if (item.fields.isNotEmpty()) {
        TypedSection(stringResource(Res.string.ui_custom_fields)) {
            item.fields.forEachIndexed { index, field ->
                if (index > 0) EditorialRowDivider()
                key(field.id) { DetailValue(field.name, field.value.toStringUnsafe(), field.isSecret, copy = copy) }
            }
        }
    }
}

@Composable
private fun PayloadField.readableValue() = when {
    key == "hidden" -> stringResource(if (value.toBoolean()) Res.string.typed_yes else Res.string.typed_no)
    key == "security" && value == "Open" -> stringResource(Res.string.typed_open)
    else -> value
}

@Composable
private fun ItemHero(item: VaultItem) {
    val type = item.body.type
    EditorialPanel(Modifier.fillMaxWidth()) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            EditorialIconTile(type.tile, Modifier.size(54.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    item.title.toStringUnsafe(), style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    EditorialBadge(stringResource(type.label))
                    item.expiresAt?.let {
                        EditorialBadge(stringResource(Res.string.typed_expires, it.dateText()), highlighted = false)
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailValue(
    label: String,
    value: String,
    masked: Boolean,
    badge: Boolean = false,
    mono: Boolean = false,
    copy: (String) -> Unit,
) {
    var visible by remember(value) { mutableStateOf(false) }
    LaunchedEffect(visible, value, masked) {
        if (visible && masked) {
            delay(15_000L)
            visible = false
        }
    }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                label, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (masked) RevealButton(label, visible) { visible = it }
            AdaptiveIconButton({ copy(value) }) {
                Icon(Icons.Default.ContentCopy, stringResource(Res.string.ui_copy_value, label), Modifier.size(20.dp))
            }
        }
        if (badge) {
            EditorialBadge(value)
        } else {
            val isHidden = masked && !visible
            val hiddenDescription = stringResource(Res.string.secure_field_password_hidden)
            val textStyle = if (mono || masked) {
                MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr)
            } else {
                MaterialTheme.typography.bodyLarge
            }
            Text(
                if (isHidden) "••••••••" else value,
                modifier = if (isHidden) {
                    Modifier.clearAndSetSemantics { contentDescription = hiddenDescription }
                } else {
                    Modifier
                },
                style = textStyle,
                fontFamily = if (mono) FontFamily.Monospace else null,
            )
        }
    }
}
