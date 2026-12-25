package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import com.passvault.core.designsystem.components.EditorialRowDivider
import com.passvault.core.designsystem.components.PassVaultAdaptiveSheetDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.model.AttachmentAvailability
import com.passvault.core.domain.model.AttachmentMetadata
import com.passvault.core.domain.model.CredentialId
import com.passvault.feature.credential.AttachmentOutputAction
import com.passvault.shared.di.TypedAttachmentFiles
import kotlinx.coroutines.CancellationException
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

@Composable
internal fun TypedAttachmentControls(id: CredentialId, changed: () -> Unit) {
    val files = koinInject<TypedAttachmentFiles>()
    var rows by remember(id) { mutableStateOf(emptyList<AttachmentMetadata>()) }
    var failed by remember(id) { mutableStateOf(false) }
    suspend fun reload() {
        rows = files.list(id)
        failed = false
    }
    LaunchedEffect(id, files) {
        try {
            reload()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    TypedSection(stringResource(Res.string.ui_encrypted_attachments)) {
        if (failed) ItemAction(Res.string.action_retry, onClick = ::reload)
        ItemAction(Res.string.ui_add_attachment, icon = Icons.Default.AttachFile) {
            if (files.add(id)) { reload(); changed() }
        }
        rows.forEach { row ->
            EditorialRowDivider()
            key(row.id) { TypedAttachmentActions(files, id, row) { reload(); changed() } }
        }
    }
}

@Composable
private fun TypedAttachmentActions(
    files: TypedAttachmentFiles,
    id: CredentialId,
    row: AttachmentMetadata,
    reload: suspend () -> Unit,
) {
    Text(stringResource(Res.string.ui_attachment_file_size, row.fileName, row.sizeBytes))
    val available = row.availability == AttachmentAvailability.AVAILABLE
    var rename by remember { mutableStateOf(false) }
    FlowRow {
        ItemAction(Res.string.ui_open_attachment, available) {
            files.open(id, row, AttachmentOutputAction.OPEN)
        }
        ItemAction(Res.string.ui_export_attachment, available) {
            files.open(id, row, AttachmentOutputAction.EXPORT)
        }
        TextButton({ rename = true }) { Text(stringResource(Res.string.ui_rename_attachment)) }
        ConfirmItemAction(Res.string.action_delete, Res.string.ui_attachment_delete_message) {
            files.delete(id, row.id)
            reload()
        }
    }
    if (rename) {
        var name by remember { mutableStateOf(row.fileName) }
        PassVaultAdaptiveSheetDialog(
            onDismissRequest = { rename = false },
            title = stringResource(Res.string.ui_attachment_rename_title),
            confirmAction = {
                ItemAction(Res.string.action_save, name.isNotBlank()) {
                    files.rename(id, row.id, name)
                    rename = false
                    reload()
                }
            },
            dismissAction = {
                TextButton({ rename = false }) { Text(stringResource(Res.string.action_cancel)) }
            },
        ) {
            OutlinedTextField(name, { name = it }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        }
    }
}
