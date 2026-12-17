package com.passvault.feature.credential.ui.components

import com.passvault.core.designsystem.platform.projectDialogTestTags
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.FilterChip
import io.github.apdelrahman1911.nativecmpkit.ui.button.AdaptiveButton
import io.github.apdelrahman1911.nativecmpkit.ui.dialog.AdaptiveAlertDialog
import io.github.apdelrahman1911.nativecmpkit.ui.dialog.uikit.AlertDialogIosActionStyle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.text.resolve
import com.passvault.core.domain.model.TotpAlgorithm
import com.passvault.feature.credential.presentation.CredentialViewModel
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TotpEnrollmentSection(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.testTag("totp.setup").fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(Res.string.ui_totp_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(Res.string.ui_totp_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        state.totpConfiguration?.let {
            ConfiguredTotpSummary(configuration = it, onEvent = onEvent)
        }
        TotpSetupFields(state = state, onEvent = onEvent)
    }

    TotpEnrollmentDialogs(state = state, onEvent = onEvent)
}

@Composable
private fun ConfiguredTotpSummary(
    configuration: com.passvault.core.domain.model.TotpConfiguration,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                stringResource(Res.string.ui_totp_configured),
                style = MaterialTheme.typography.titleSmall,
            )
            configurationLabel(configuration.issuer, configuration.accountName)?.let { label ->
                Text(text = label, style = MaterialTheme.typography.bodyMedium)
            }
            Text(
                text = stringResource(
                    Res.string.ui_totp_configuration_summary,
                    configuration.algorithm.name,
                    configuration.digits,
                    configuration.periodSeconds,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                modifier = Modifier.testTag("totp.remove"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnTotpRemoveClick) },
            ) {
                Icon(Icons.Default.Delete, contentDescription = null)
                Text(stringResource(Res.string.ui_totp_remove))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TotpSetupFields(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    TotpSecretInput(state = state, onEvent = onEvent)
    TotpAlgorithmSelector(state = state, onEvent = onEvent)
    TotpCodeParameters(state = state, onEvent = onEvent)
    TotpSetupActions(state = state, onEvent = onEvent)
    Text(
        text = stringResource(Res.string.ui_totp_device_time_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun TotpSecretInput(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    SecureTextField(
        revealModifier = Modifier.testTag("totp.reveal"),
        value = state.totpSetupInput,
        onValueChange = {
            onEvent(CredentialViewModel.CredentialEvent.OnTotpSetupInputChanged(it))
        },
        label = stringResource(Res.string.ui_totp_setup_key_or_uri),
        supportingText = stringResource(Res.string.ui_totp_setup_hint),
        errorMessage = state.totpSetupError?.resolve(),
        isError = state.totpSetupError != null,
        modifier = Modifier.testTag("totp.secret").fillMaxWidth(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TotpAlgorithmSelector(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    Text(stringResource(Res.string.ui_totp_algorithm), style = MaterialTheme.typography.labelLarge)
    FlowRow(
        modifier = Modifier.testTag("totp.algorithm").fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TotpAlgorithm.entries.forEach { algorithm ->
            FilterChip(
                modifier = Modifier.testTag("totp.algorithm.${algorithm.name}"),
                selected = state.totpAlgorithm == algorithm,
                onClick = {
                    onEvent(CredentialViewModel.CredentialEvent.OnTotpAlgorithmChanged(algorithm))
                },
                label = { Text(algorithm.name) },
            )
        }
    }
}

@Composable
private fun TotpCodeParameters(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    Text(stringResource(Res.string.ui_totp_digits), style = MaterialTheme.typography.labelLarge)
    Row(modifier = Modifier.testTag("totp.digits"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(6, 8).forEach { digits ->
            FilterChip(
                modifier = Modifier.testTag("totp.digits.$digits"),
                selected = state.totpDigits == digits,
                onClick = {
                    onEvent(CredentialViewModel.CredentialEvent.OnTotpDigitsChanged(digits))
                },
                label = { Text(digits.toString()) },
            )
        }
    }
    OutlinedTextField(
        value = state.totpPeriodInput,
        onValueChange = { onEvent(CredentialViewModel.CredentialEvent.OnTotpPeriodChanged(it)) },
        label = { Text(stringResource(Res.string.ui_totp_period_seconds)) },
        modifier = Modifier.testTag("totp.period").fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}

@Composable
private fun TotpSetupActions(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    AdaptiveButton(
        onClick = { onEvent(CredentialViewModel.CredentialEvent.OnTotpAddClick) },
        enabled = state.totpSetupInput.isNotBlank(),
        modifier = Modifier
            .testTag(if (state.totpConfiguration == null) "totp.save" else "totp.replace")
            .fillMaxWidth(),
    ) {
        Text(
            stringResource(
                if (state.totpConfiguration == null) {
                    Res.string.ui_totp_add
                } else {
                    Res.string.ui_totp_replace
                },
            ),
        )
    }
    OutlinedButton(
        onClick = { onEvent(CredentialViewModel.CredentialEvent.OnTotpScanClick) },
        modifier = Modifier.testTag("totp.scan").fillMaxWidth(),
    ) {
        Icon(Icons.Default.QrCodeScanner, contentDescription = null)
        Spacer(modifier = Modifier.width(8.dp))
        Text(stringResource(Res.string.ui_totp_scan_qr))
    }
}

@Composable
private fun TotpEnrollmentDialogs(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    if (state.showTotpScanner) {
        TotpQrScannerDialog(
            onPayload = { onEvent(CredentialViewModel.CredentialEvent.OnTotpQrScanned(it)) },
            onCancel = { onEvent(CredentialViewModel.CredentialEvent.OnTotpScanCancel) },
            onError = { onEvent(CredentialViewModel.CredentialEvent.OnTotpScanError) },
        )
    }
    if (state.showTotpReplaceConfirmation) {
        TotpReplaceDialog(onEvent = onEvent)
    }

    if (state.showTotpRemoveConfirmation) {
        TotpRemoveDialog(onEvent = onEvent)
    }
}

@Composable
private fun TotpReplaceDialog(onEvent: (CredentialViewModel.CredentialEvent) -> Unit) {
    val replaceLabel = stringResource(Res.string.ui_totp_replace)
    val cancelLabel = stringResource(Res.string.action_cancel)
    AdaptiveAlertDialog(
        onConfirm = { onEvent(CredentialViewModel.CredentialEvent.OnTotpReplaceConfirm) },
        onDismiss = { onEvent(CredentialViewModel.CredentialEvent.OnTotpReplaceCancel) },
        confirmText = replaceLabel,
        dismissText = cancelLabel,
        title = stringResource(Res.string.ui_totp_replace_title),
        text = stringResource(Res.string.ui_totp_replace_message),
        iosDismissButtonStyle = AlertDialogIosActionStyle.Cancel,
        modifier = Modifier.projectDialogTestTags().testTag("dialog.replaceTotp"),
        materialConfirmButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.confirm"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnTotpReplaceConfirm) },
            ) {
                Text(replaceLabel)
            }
        },
        materialDismissButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.cancel"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnTotpReplaceCancel) },
            ) {
                Text(cancelLabel)
            }
        },
    )
}

@Composable
private fun TotpRemoveDialog(onEvent: (CredentialViewModel.CredentialEvent) -> Unit) {
    val removeLabel = stringResource(Res.string.ui_totp_remove)
    val cancelLabel = stringResource(Res.string.action_cancel)
    AdaptiveAlertDialog(
        onConfirm = { onEvent(CredentialViewModel.CredentialEvent.OnTotpRemoveConfirm) },
        onDismiss = { onEvent(CredentialViewModel.CredentialEvent.OnTotpRemoveCancel) },
        confirmText = removeLabel,
        dismissText = cancelLabel,
        title = stringResource(Res.string.ui_totp_remove_title),
        text = stringResource(Res.string.ui_totp_remove_message),
        iosConfirmButtonStyle = AlertDialogIosActionStyle.Destructive,
        iosDismissButtonStyle = AlertDialogIosActionStyle.Cancel,
        modifier = Modifier.projectDialogTestTags().testTag("dialog.removeTotp"),
        materialConfirmButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.confirm"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnTotpRemoveConfirm) },
            ) {
                Text(
                    text = removeLabel,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        materialDismissButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.cancel"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnTotpRemoveCancel) },
            ) {
                Text(cancelLabel)
            }
        },
    )
}

private fun configurationLabel(issuer: String?, accountName: String?): String? =
    listOfNotNull(issuer, accountName)
        .filter(String::isNotBlank)
        .joinToString(" · ")
        .takeIf(String::isNotBlank)
