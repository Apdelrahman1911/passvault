package com.passvault.shared.expansion

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import com.passvault.core.designsystem.components.PassVaultAdaptiveDropDown
import io.github.apdelrahman1911.nativecmpkit.ui.ExperimentalNativeCmpKitUiApi
import io.github.apdelrahman1911.nativecmpkit.ui.dialog.AdaptiveAlertDialog
import io.github.apdelrahman1911.nativecmpkit.ui.dialog.uikit.AlertDialogIosActionStyle
import io.github.apdelrahman1911.nativecmpkit.ui.dropdown.AdaptiveDropDownItem
import io.github.apdelrahman1911.nativecmpkit.ui.uikit.UIKitImage
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

@Composable
internal fun ConfirmExpansionAction(title: StringResource, dismiss: () -> Unit, confirm: () -> Unit) {
    AdaptiveAlertDialog(
        onConfirm = confirm,
        onDismiss = dismiss,
        confirmText = stringResource(Res.string.exp_confirm),
        dismissText = stringResource(Res.string.action_cancel),
        title = stringResource(title),
        text = "",
        iosDismissButtonStyle = AlertDialogIosActionStyle.Cancel,
    )
}

@OptIn(ExperimentalNativeCmpKitUiApi::class)
@Composable
internal fun <T> PanelChoice(
    current: String,
    choices: List<T>,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val iosItems = choices.map { value ->
        val text = label(value)
        AdaptiveDropDownItem(
            title = text,
            iosIcon = if (text == current) UIKitImage.SystemName("checkmark") else null,
            onClick = {
                open = false
                onSelect(value)
            },
        )
    }
    Box {
        OutlinedButton(onClick = { open = true }, enabled = choices.isNotEmpty()) { Text(current) }
        PassVaultAdaptiveDropDown(
            expanded = open,
            onDismissRequest = { open = false },
            iosItems = iosItems,
        ) {
            choices.forEach { value ->
                DropdownMenuItem(
                    text = { Text(label(value)) },
                    onClick = {
                        open = false
                        onSelect(value)
                    },
                )
            }
        }
    }
}

@Composable
internal fun AuditPanel(controller: ExpansionAudit, services: LiveExpansionPanels, dismiss: () -> Unit) {
    val task = rememberPanelTask(services)
    var records by remember { mutableStateOf(emptyList<ExpansionAuditRecord>()) }
    var category by remember { mutableStateOf<AuditCategory?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    LoadPanel(task) { records = controller.snapshot() }
    val visible = records.filter { category == null || it.event.category == category }
    ExpansionDialog(Res.string.exp_audit, dismiss, task) {
        PanelChoice(stringResource(category.label), listOf(null) + AuditCategory.entries, {
            stringResource(it.label)
        }) { category = it }
        PanelButton(Res.string.action_retry, !task.busy) { task.run { records = controller.snapshot() } }
        PanelButton(Res.string.live_audit_copy, !task.busy && visible.isNotEmpty()) {
            task.run { services.copySensitive(controller.summary(visible)) }
        }
        PanelButton(Res.string.live_audit_clear, !task.busy && records.isNotEmpty()) { confirmClear = true }
        if (visible.isEmpty()) Text(stringResource(Res.string.live_audit_empty))
        visible.forEach { record ->
            Text(stringResource(
                Res.string.live_audit_row,
                Instant.fromEpochMilliseconds(record.epochMillis).toString(),
                stringResource(record.event.label),
                stringResource(record.outcome.label),
            ))
        }
    }
    if (confirmClear) {
        ConfirmExpansionAction(Res.string.live_audit_clear, { confirmClear = false }) {
            confirmClear = false
            task.run {
                controller.clear()
                records = controller.snapshot()
            }
        }
    }
}

private val AuditCategory?.label get() = when (this) {
    null -> Res.string.exp_all
    AuditCategory.Security -> Res.string.exp_security
    AuditCategory.Vault -> Res.string.live_audit_vault
    AuditCategory.Sync -> Res.string.exp_sync
    AuditCategory.Api -> Res.string.exp_api
}

private val ExpansionEvent.label get() = when (this) {
    ExpansionEvent.RecoveryGenerated -> Res.string.exp_generate_kit
    ExpansionEvent.RecoveryVerified -> Res.string.exp_verify_kit
    ExpansionEvent.RecoveryRevoked -> Res.string.live_recovery_revoke
    ExpansionEvent.EmergencyEnrolled -> Res.string.live_emergency_enroll
    ExpansionEvent.EmergencyRequested -> Res.string.live_emergency_request
    ExpansionEvent.EmergencyApproved -> Res.string.exp_approve
    ExpansionEvent.EmergencyDenied -> Res.string.exp_deny
    ExpansionEvent.EmergencyCancelled -> Res.string.live_emergency_cancel
    ExpansionEvent.EmergencyRevoked -> Res.string.live_emergency_revoke
    ExpansionEvent.Backup -> Res.string.live_backup_run
    ExpansionEvent.ShareCreated -> Res.string.exp_sealed
    ExpansionEvent.ShareImported -> Res.string.live_share_import
    ExpansionEvent.SyncConfigured -> Res.string.live_sync_configuration
    ExpansionEvent.SyncRun -> Res.string.live_sync_now
    ExpansionEvent.SyncPaired -> Res.string.exp_pair
    ExpansionEvent.SyncRevoked -> Res.string.exp_revoke
    ExpansionEvent.ApiRequest -> Res.string.exp_api
}

internal val AuditOutcome.label get() = when (this) {
    AuditOutcome.Succeeded -> Res.string.live_ok
    AuditOutcome.Failed -> Res.string.live_failed
}

@Composable
internal fun BackupPanel(controller: ScheduledBackupController, services: LiveExpansionPanels, dismiss: () -> Unit) {
    val task = rememberPanelTask(services)
    var current by remember { mutableStateOf<BackupSchedule?>(null) }
    LoadPanel(task) { current = controller.current() }
    ExpansionDialog(Res.string.item_schedule, dismiss, task) {
        val schedule = current
        if (schedule != null) {
            BackupSettings(schedule, task) { enabled, cadence, retention, password ->
                controller.configure(enabled, cadence, retention, password)
                current = controller.current()
            }
            BackupRun(schedule, task) { password ->
                val outcome = controller.runNow(password)
                current = outcome
                services.audit?.record(ExpansionEvent.Backup, requireNotNull(outcome.lastOutcome))
            }
        }
    }
}

@Composable
private fun BackupSettings(schedule: BackupSchedule, task: PanelTask, save: suspend (
    Boolean, BackupCadence, Int, com.passvault.core.domain.model.SensitiveText?,
) -> Unit) {
    var enabled by remember(schedule.enabled) { mutableStateOf(schedule.enabled) }
    var cadence by remember(schedule.cadence) { mutableStateOf(schedule.cadence) }
    var retention by remember(schedule.retention) { mutableStateOf(schedule.retention.toString()) }
    val password = rememberSecretInput()
    PanelButton(if (enabled) Res.string.live_backup_disable else Res.string.live_backup_enable, !task.busy) {
        enabled = !enabled
    }
    PanelChoice(stringResource(cadence.label), BackupCadence.entries, { stringResource(it.label) }) { cadence = it }
    PanelInput(retention, { retention = it.take(2) }, Res.string.live_backup_retention)
    val count = retention.toIntOrNull()
    if (enabled) {
        Text(stringResource(Res.string.live_backup_password))
        password.Field(Res.string.ui_backup_passphrase)
    }
    val canSave = count != null && count in 1..BackupSchedule.MAX_BACKUPS &&
        (!enabled || schedule.enabled || password.text.isNotEmpty())
    PanelButton(Res.string.action_save, !task.busy && canSave) {
        val credential = if (enabled && password.text.isNotEmpty()) password.take() else null
        val selectedEnabled = enabled
        val selectedCadence = cadence
        task.run(credential) { save(selectedEnabled, selectedCadence, requireNotNull(count), credential) }
    }
}

@Composable
private fun BackupRun(
    schedule: BackupSchedule,
    task: PanelTask,
    execute: suspend (com.passvault.core.domain.model.SensitiveText?) -> Unit,
) {
    val password = rememberSecretInput()
    if (!schedule.enabled) password.Field(Res.string.ui_backup_passphrase)
    schedule.lastRun?.let {
        Text(stringResource(Res.string.live_backup_last_run, Instant.fromEpochMilliseconds(it).toString()))
    }
    schedule.lastOutcome?.let { Text(stringResource(it.label)) }
    PanelButton(Res.string.live_backup_run, !task.busy && (schedule.enabled || password.text.isNotEmpty())) {
        val credential = if (schedule.enabled) null else password.take()
        task.run(credential) { execute(credential) }
    }
}

private val BackupCadence.label get() = when (this) {
    BackupCadence.Daily -> Res.string.live_backup_daily
    BackupCadence.Weekly -> Res.string.live_backup_weekly
    BackupCadence.Monthly -> Res.string.live_backup_monthly
}

@Composable
internal fun SharingPanel(controller: EncryptedSharing, services: LiveExpansionPanels, dismiss: () -> Unit) {
    val task = rememberPanelTask(services)
    var choices by remember { mutableStateOf(emptyList<ShareItem>()) }
    var importing by remember { mutableStateOf(false) }
    LoadPanel(task) { choices = controller.choices() }
    ExpansionDialog(Res.string.settings_encrypted_sharing, dismiss, task) {
        controller.trust?.let { ShareTrustControls(it, task, services.copySensitive) }
        PanelButton(if (importing) Res.string.live_share_create else Res.string.live_share_import, !task.busy) {
            importing = !importing
        }
        if (importing) SharingImport(controller, task) { choices = controller.choices() }
        else SharingCreate(controller, choices, task, services.copySensitive)
    }
}

@Composable
private fun ShareTrustControls(trust: SharingTrust, task: PanelTask, copy: suspend (String) -> Unit) {
    var card by remember { mutableStateOf("") }
    Text(stringResource(Res.string.live_share_verify_peer))
    PanelButton(Res.string.live_share_copy_identity, !task.busy) { task.run { copy(trust.local.card) } }
    PanelButton(Res.string.live_share_copy_key, !task.busy) { task.run { copy(trust.ownKey()) } }
    PanelInput(card, { card = it.take(128) }, Res.string.live_share_identity)
    PanelButton(Res.string.live_share_pin, !task.busy && card.isNotBlank()) {
        val submitted = card
        task.run {
            trust.pin(submitted)
            card = ""
            task.notify(Res.string.live_ok)
        }
    }
}

@Composable
private fun SharingCreate(
    sharing: EncryptedSharing,
    choices: List<ShareItem>,
    task: PanelTask,
    copy: suspend (String) -> Unit,
) {
    var selected by remember { mutableStateOf<ShareItem?>(null) }
    var peer by remember { mutableStateOf("") }
    var hours by remember { mutableStateOf("24") }
    var envelope by remember { mutableStateOf<String?>(null) }
    val password = rememberSecretInput()
    val item = selected
    val duration = hours.toIntOrNull()
    Text(stringResource(Res.string.live_share_single_use))
    PanelChoice(item?.title ?: stringResource(Res.string.live_share_note), choices, { it.title }) { selected = it }
    PanelInput(peer, { peer = it.take(128) }, Res.string.item_public_key)
    PanelInput(hours, { hours = it.take(3) }, Res.string.live_share_hours)
    password.Field(Res.string.item_passphrase)
    val canSeal = item != null && duration != null && duration in 1..720 && peer.isNotBlank() &&
        password.text.length >= 12
    PanelButton(Res.string.live_share_create, !task.busy && canSeal) {
        val secret = password.take()
        val recipient = peer
        task.run(secret, ExpansionEvent.ShareCreated) {
            envelope = sharing.seal(requireNotNull(item).id, recipient, requireNotNull(duration).hours, secret)
        }
    }
    envelope?.let { wire -> SealedShare(wire, task, copy) }
}

@Composable
private fun SealedShare(wire: String, task: PanelTask, copy: suspend (String) -> Unit) {
    Text(stringResource(Res.string.exp_sealed))
    SelectionContainer { Text(wire.take(256)) }
    PanelButton(Res.string.action_copy, !task.busy) { task.run { copy(wire) } }
}

@Composable
private fun SharingImport(controller: EncryptedSharing, task: PanelTask, update: suspend () -> Unit) {
    var wire by remember { mutableStateOf("") }
    val password = rememberSecretInput()
    PanelInput(wire, { wire = it.take(12 * 1024 * 1024) }, Res.string.exp_envelope, multiLine = true)
    password.Field(Res.string.item_passphrase)
    PanelButton(Res.string.live_share_import, !task.busy && wire.isNotBlank() && password.text.isNotEmpty()) {
        val secret = password.take()
        val envelope = wire.trim()
        task.run(secret, ExpansionEvent.ShareImported) {
            controller.import(envelope, secret)
            wire = ""
            task.notify(Res.string.live_ok)
            update()
        }
    }
}

@Composable
internal fun ProfilesPanel(controller: DeveloperProfiles, services: LiveExpansionPanels, dismiss: () -> Unit) {
    val task = rememberPanelTask(services)
    var profiles by remember { mutableStateOf(emptyList<DeveloperProfile>()) }
    LoadPanel(task) { profiles = controller.profiles() }
    ExpansionDialog(Res.string.settings_dev_vault_profiles, dismiss, task) {
        if (profiles.isEmpty()) Text(stringResource(Res.string.live_profiles_empty))
        profiles.forEach { profile ->
            Text(profile.name ?: stringResource(Res.string.live_profiles_no_folder))
            Text(stringResource(Res.string.live_profiles_items, profile.itemCount))
            profile.certificates.forEach { (status, count) ->
                Text(stringResource(Res.string.live_profiles_count, stringResource(status.label), count))
            }
        }
    }
}

private val CertificateState.label get() = when (this) {
    CertificateState.Expired -> Res.string.live_profiles_expired
    CertificateState.ExpiringSoon -> Res.string.live_profiles_expiring
    CertificateState.Valid -> Res.string.live_profiles_valid
    CertificateState.Unknown -> Res.string.live_profiles_unknown
}
