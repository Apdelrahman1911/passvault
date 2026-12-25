package com.passvault.feature.backup.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import io.github.nativra.ui.dialog.AdaptiveAlertDialog
import io.github.nativra.ui.dialog.uikit.AlertDialogIosActionStyle
import io.github.nativra.ui.progress.AdaptiveCircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.platform.projectDialogTestTags
import com.passvault.core.designsystem.text.resolve
import com.passvault.feature.backup.presentation.BackupRestoreFreshness
import com.passvault.feature.backup.presentation.BackupViewModel
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun BackupFilePickerAction(
    state: BackupViewModel.BackupState,
    onEvent: (BackupViewModel.BackupEvent) -> Unit,
) {
    FilledTonalButton(
        onClick = { onEvent(BackupViewModel.BackupEvent.OnImportFilePickerClick) },
        modifier = Modifier.testTag("backup.pickSource").fillMaxWidth(),
        enabled = !state.hasActiveOperation,
    ) {
        Icon(Icons.Default.FolderOpen, contentDescription = null)
        Text(
            stringResource(Res.string.ui_choose_encrypted_backup),
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@Composable
internal fun SelectedBackupCard(state: BackupViewModel.BackupState) {
    if (state.selectedImportDisplayName.isBlank()) return
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                stringResource(Res.string.ui_selected_file),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                state.selectedImportDisplayName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                when (state.detectedImportFormat) {
                    BackupViewModel.ImportFormat.ENCRYPTED ->
                        stringResource(Res.string.ui_passvault_encrypted_backup)
                    BackupViewModel.ImportFormat.UNKNOWN ->
                        stringResource(Res.string.ui_unsupported_file_type)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun BackupImportPassphrase(
    state: BackupViewModel.BackupState,
    onEvent: (BackupViewModel.BackupEvent) -> Unit,
) {
    if (state.detectedImportFormat == BackupViewModel.ImportFormat.ENCRYPTED) {
        SecureTextField(
            revealModifier = Modifier.testTag("backup.reveal"),
            value = state.importPassword,
            onValueChange = {
                onEvent(BackupViewModel.BackupEvent.OnImportPasswordChanged(it))
            },
            modifier = Modifier.testTag("backup.password").fillMaxWidth(),
            label = stringResource(Res.string.ui_backup_passphrase),
            supportingText = stringResource(
                Res.string.ui_the_passphrase_used_when_this_file_was_created,
            ),
            enabled = !state.isImporting,
        )
    }
}

@Composable
internal fun RestorePreviewCard(preview: BackupViewModel.ImportPreview?) {
    if (preview == null) return
    Card(modifier = Modifier.testTag("backup.summary").fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Info, contentDescription = null)
                Text(
                    stringResource(Res.string.ui_validated_restore_preview),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            RestorePreviewCounts(preview)
            RestoreSnapshotMetadata(preview.freshness)
            if (preview.attachmentCount > 0) {
                Text(
                    pluralStringResource(
                        Res.plurals.ui_attachment_record_count,
                        preview.attachmentCount,
                        preview.attachmentCount,
                    ),
                )
            }
            preview.warnings.forEach { warning ->
                Text(
                    stringResource(Res.string.ui_bullet_value, warning.resolve()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun RestoreSnapshotMetadata(freshness: BackupRestoreFreshness) {
    freshness.authenticatedTimestamp?.let {
        Text(stringResource(Res.string.backup_authenticated_timestamp, it.toString()))
    }
    freshness.authenticatedGeneration?.let {
        Text(stringResource(Res.string.backup_authenticated_generation, it.value))
    }
    restoreFreshnessWarning(freshness.status)?.let {
        Text(stringResource(it), color = MaterialTheme.colorScheme.error)
    }
}

private fun restoreFreshnessWarning(status: BackupRestoreFreshness.Status) = when (status) {
    BackupRestoreFreshness.Status.UNKNOWN -> Res.string.backup_rollback_unknown
    BackupRestoreFreshness.Status.OLDER -> Res.string.backup_rollback_older
    BackupRestoreFreshness.Status.CURRENT_OR_NEWER -> null
}

@Composable
private fun RestorePreviewCounts(preview: BackupViewModel.ImportPreview) {
    Text(
        stringResource(
            Res.string.ui_backup_preview_counts,
            pluralStringResource(
                Res.plurals.ui_credential_count,
                preview.credentialCount,
                preview.credentialCount,
            ),
            pluralStringResource(
                Res.plurals.ui_folder_count,
                preview.folderCount,
                preview.folderCount,
            ),
            pluralStringResource(
                Res.plurals.ui_tag_count,
                preview.tagCount,
                preview.tagCount,
            ),
        ),
    )
}

@Composable
internal fun BackupAnalysisProgress(isAnalyzing: Boolean) {
    if (isAnalyzing) {
        LinearProgressIndicator(modifier = Modifier.testTag("backup.progress").fillMaxWidth())
        Text(
            stringResource(Res.string.ui_validating_backup),
            modifier = Modifier.testTag("backup.validate"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun BackupRestoreAction(
    state: BackupViewModel.BackupState,
    onEvent: (BackupViewModel.BackupEvent) -> Unit,
) {
    Button(
        onClick = { onEvent(BackupViewModel.BackupEvent.OnImportClick) },
        modifier = Modifier.testTag("backup.restore").fillMaxWidth(),
        enabled = state.canImport,
    ) {
        if (state.isImporting) {
            AdaptiveCircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                color = LocalContentColor.current,
                strokeWidth = 2.dp,
            )
            Text(
                stringResource(Res.string.ui_restoring),
                modifier = Modifier.padding(start = 8.dp),
            )
        } else {
            Icon(Icons.Default.Download, contentDescription = null)
            Text(
                stringResource(Res.string.ui_review_and_restore),
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

@Composable
internal fun BackupRestoreProgress(state: BackupViewModel.BackupState) {
    if (state.isImporting) {
        LinearProgressIndicator(
            progress = { state.importProgress / 100f },
            modifier = Modifier.testTag("backup.progress").fillMaxWidth(),
        )
    }
}

@Composable
internal fun RestoreConfirmationDialog(
    state: BackupViewModel.BackupState,
    onEvent: (BackupViewModel.BackupEvent) -> Unit,
) {
    if (!state.showRestoreConfirmation) return
    val preview = state.importPreview ?: return
    val warning = restoreFreshnessWarning(preview.freshness.status)
    val baseMessage = stringResource(Res.string.ui_restore_backup_confirmation_message)
    val fullMessage = if (warning != null) "$baseMessage\n\n${stringResource(warning)}" else baseMessage
    val confirmLabel = stringResource(
        if (warning == null) Res.string.ui_restore_and_lock else Res.string.backup_confirm_rollback,
    )
    val cancelLabel = stringResource(Res.string.action_cancel)
    AdaptiveAlertDialog(
        onConfirm = { onEvent(BackupViewModel.BackupEvent.OnRestoreConfirmClick) },
        onDismiss = { onEvent(BackupViewModel.BackupEvent.OnRestoreCancelClick) },
        confirmText = confirmLabel,
        dismissText = cancelLabel,
        title = stringResource(Res.string.ui_replace_the_current_vault),
        text = fullMessage,
        iosConfirmButtonStyle = AlertDialogIosActionStyle.Destructive,
        iosDismissButtonStyle = AlertDialogIosActionStyle.Cancel,
        modifier = Modifier.projectDialogTestTags().testTag("dialog.restore"),
        materialConfirmButton = {
            Button(
                modifier = Modifier.testTag("dialog.confirm"),
                onClick = { onEvent(BackupViewModel.BackupEvent.OnRestoreConfirmClick) },
            ) {
                Text(confirmLabel)
            }
        },
        materialDismissButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.cancel"),
                onClick = { onEvent(BackupViewModel.BackupEvent.OnRestoreCancelClick) },
            ) {
                Text(cancelLabel)
            }
        },
    )
}
