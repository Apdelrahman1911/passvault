package com.passvault.feature.settings.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import io.github.nativra.ui.dialog.AdaptiveAlertDialog
import io.github.nativra.ui.dialog.uikit.AlertDialogIosActionStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.EditorialChoice
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.EditorialSectionLabel
import com.passvault.core.designsystem.components.EditorialStatusBanner
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

enum class KdfProfile(val title: StringResource) {
    Interactive(Res.string.exp_interactive), Moderate(Res.string.exp_moderate),
    High(Res.string.exp_high), Paranoid(Res.string.exp_paranoid),
}
enum class AuditCategory(val title: StringResource) { Access(Res.string.exp_access), Keys(Res.string.exp_key) }
enum class AuditIntegrity(val title: StringResource) {
    Unknown(Res.string.exp_unchecked), Verified(Res.string.exp_verified), Tampered(Res.string.exp_tamper),
}

enum class AuditEvent(val category: AuditCategory, val title: StringResource) {
    Revoke(AuditCategory.Access, Res.string.exp_revoke),
    Approve(AuditCategory.Access, Res.string.exp_approve),
    Deny(AuditCategory.Access, Res.string.exp_deny),
    Rotate(AuditCategory.Keys, Res.string.exp_rotate),
    ChangeProfile(AuditCategory.Keys, Res.string.exp_kdf),
    GenerateKit(AuditCategory.Keys, Res.string.exp_generate_kit),
    VerifyKit(AuditCategory.Keys, Res.string.exp_verify_kit),
}

data class AuditRecord(val epochMillis: Long, val event: AuditEvent)
data class AdvancedSecurityState(
    val breachMonitoring: Boolean = false,
    val profile: KdfProfile? = null,
    val benchmarkMillis: Long? = null,
    val waitingDays: Int? = null,
    val pendingRequest: String? = null,
    val integrity: AuditIntegrity = AuditIntegrity.Unknown,
    val events: List<AuditRecord> = emptyList(),
)

sealed interface SecurityCommand {
    data class Monitor(val enabled: Boolean) : SecurityCommand
    data class ChangeProfile(val profile: KdfProfile) : SecurityCommand
    data class WaitingPeriod(val days: Int) : SecurityCommand
    data class Review(val requestId: String, val approve: Boolean) : SecurityCommand
    data object OfflineBundle : SecurityCommand
    data object Benchmark : SecurityCommand
    data object GenerateKit : SecurityCommand
    data object VerifyKit : SecurityCommand
    data object ReauthenticateAndRotate : SecurityCommand
}

@Composable
fun AdvancedSecurityScreen(state: AdvancedSecurityState, onEvent: ((SecurityCommand) -> Unit)?) {
    AdvancedSecurityScreen(state, onEvent, kdfControls = null)
}

@Composable
fun AdvancedSecurityScreen(
    state: AdvancedSecurityState,
    onEvent: ((SecurityCommand) -> Unit)?,
    kdfControls: (@Composable () -> Unit)?,
) {
    AdvancedSecurityScreen(state, onEvent, kdfControls, onOpenRecoveryKit = null)
}

@Composable
fun AdvancedSecurityScreen(
    state: AdvancedSecurityState,
    onEvent: ((SecurityCommand) -> Unit)?,
    kdfControls: (@Composable () -> Unit)?,
    onOpenRecoveryKit: (() -> Unit)? = null,
    onOpenEmergencyAccess: (() -> Unit)? = null,
    onRotateVaultKey: (() -> Unit)? = null,
    onOpenAuditLog: (() -> Unit)? = null,
    onOpenScheduledBackups: (() -> Unit)? = null,
) {
    EditorialPanel(Modifier.fillMaxWidth()) {
        SettingsToggleRow(
            label = stringResource(Res.string.exp_breach),
            checked = state.breachMonitoring,
            role = Role.Switch,
            enabled = onEvent != null,
            modifier = Modifier.testTag("security.breachMonitoring"),
        ) { onEvent?.invoke(SecurityCommand.Monitor(it)) }
        Text(
            stringResource(Res.string.exp_privacy),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val colors = MaterialTheme.colorScheme
        OutlinedButton(
            onClick = { onEvent?.invoke(SecurityCommand.OfflineBundle) },
            modifier = Modifier.fillMaxWidth(),
            enabled = onEvent != null,
            border = BorderStroke(1.dp, if (onEvent != null) colors.outline else colors.outlineVariant),
        ) { Text(stringResource(Res.string.exp_offline)) }
    }
    EditorialSectionLabel(stringResource(Res.string.security_keys))
    EditorialPanel(Modifier.fillMaxWidth()) {
        EditorialStatusBanner(
            Icons.Default.Warning,
            stringResource(Res.string.exp_kdf),
            stringResource(Res.string.exp_downgrade),
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        )
        if (kdfControls != null) {
            kdfControls()
        } else {
            LegacyKdfControls(state, onEvent)
        }
        val rotate = onRotateVaultKey ?: onEvent?.let { handle ->
            { handle(SecurityCommand.ReauthenticateAndRotate) }
        }
        RotationControl(rotate)
    }
    EditorialSectionLabel(stringResource(Res.string.security_recovery))
    EditorialPanel(Modifier.fillMaxWidth()) {
        if (onEvent != null || (onOpenRecoveryKit == null && onOpenEmergencyAccess == null)) {
            RecoveryControls(state, onEvent)
        }
        onOpenRecoveryKit?.let { Action(Res.string.settings_recovery_kit, click = it) }
        onOpenEmergencyAccess?.let { Action(Res.string.settings_emergency_access, click = it) }
    }
    EditorialPanel(Modifier.fillMaxWidth()) {
        if (onEvent != null || onOpenAuditLog == null) {
            AuditViewer(state)
        }
        onOpenAuditLog?.let { Action(Res.string.settings_open_audit_log, click = it) }
        onOpenScheduledBackups?.let { Action(Res.string.item_schedule, click = it) }
    }
}

@Composable
private fun LegacyKdfControls(
    state: AdvancedSecurityState,
    onEvent: ((SecurityCommand) -> Unit)?,
) {
    ProfileSelector(state.profile, onEvent)
    Action(Res.string.exp_benchmark, onEvent != null) { onEvent?.invoke(SecurityCommand.Benchmark) }
    state.benchmarkMillis?.let { millis ->
        val label = stringResource(state.profile?.title ?: Res.string.exp_benchmark)
        Text(stringResource(Res.string.kdf_measurement, label, millis))
    }
}

@Composable
private fun ProfileSelector(current: KdfProfile?, onEvent: ((SecurityCommand) -> Unit)?) {
    var selected by remember(current) { mutableStateOf(current) }
    EditorialChoice(selected, KdfProfile.entries, { it?.let { p -> stringResource(p.title) } ?: "—" }) {
        selected = it
    }
    if (onEvent == null) Text(stringResource(Res.string.exp_unavailable))
    Action(Res.string.exp_confirm, onEvent != null && selected != null && selected != current) {
        selected?.let { onEvent?.invoke(SecurityCommand.ChangeProfile(it)) }
    }
}

@Composable
private fun RecoveryControls(state: AdvancedSecurityState, onEvent: ((SecurityCommand) -> Unit)?) {
    Action(Res.string.exp_generate_kit, onEvent != null) { onEvent?.invoke(SecurityCommand.GenerateKit) }
    Action(Res.string.exp_verify_kit, onEvent != null) { onEvent?.invoke(SecurityCommand.VerifyKit) }
    Text(stringResource(Res.string.exp_waiting))
    if (onEvent != null) EditorialChoice(state.waitingDays, listOf(1, 3, 7, 14, 30), { it?.toString() ?: "—" }) {
        it?.let { days -> onEvent(SecurityCommand.WaitingPeriod(days)) }
    }
    state.pendingRequest?.let { id ->
        Action(Res.string.exp_approve, onEvent != null) { onEvent?.invoke(SecurityCommand.Review(id, true)) }
        Action(Res.string.exp_deny, onEvent != null) { onEvent?.invoke(SecurityCommand.Review(id, false)) }
    }
}

@Composable
private fun AuditViewer(state: AdvancedSecurityState) {
    var filter by remember { mutableStateOf<AuditCategory?>(null) }
    Text(stringResource(Res.string.exp_audit), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(state.integrity.title))
    EditorialChoice(filter, listOf(null) + AuditCategory.entries, { stringResource(it?.title ?: Res.string.exp_all) }) {
        filter = it
    }
    state.events.filter { filter == null || filter == it.event.category }.forEach {
        val timestamp = kotlin.time.Instant.fromEpochMilliseconds(it.epochMillis)
        Text(timestamp.toString() + " · " + stringResource(it.event.title))
    }
}

@Composable
private fun RotationControl(onRotate: (() -> Unit)?) {
    var open by remember { mutableStateOf(false) }
    Action(Res.string.exp_rotate, onRotate != null) { open = true }
    if (open) AdaptiveAlertDialog(
        onConfirm = {
            open = false
            onRotate?.invoke()
        },
        onDismiss = { open = false },
        confirmText = stringResource(Res.string.exp_confirm),
        dismissText = stringResource(Res.string.exp_cancel),
        title = stringResource(Res.string.exp_rotate),
        text = stringResource(Res.string.exp_reauth),
        iosConfirmButtonStyle = AlertDialogIosActionStyle.Destructive,
        iosDismissButtonStyle = AlertDialogIosActionStyle.Cancel,
        materialConfirmButton = {
            Action(Res.string.exp_confirm) {
                open = false
                onRotate?.invoke()
            }
        },
        materialDismissButton = { Action(Res.string.exp_cancel) { open = false } },
    )
}
