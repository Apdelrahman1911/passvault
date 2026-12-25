package com.passvault.shared.expansion

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.model.SensitiveText
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

@Composable
internal fun RecoveryPanel(controller: RecoveryKitController, services: LiveExpansionPanels, dismiss: () -> Unit) {
    val task = rememberPanelTask(services)
    val input = rememberSecretInput()
    var fingerprint by remember { mutableStateOf<String?>(null) }
    var code by remember { mutableStateOf<SensitiveText?>(null) }
    DisposableEffect(controller) {
        onDispose {
            code?.clear()
            code = null
        }
    }
    LoadPanel(task) { fingerprint = controller.fingerprint() }
    ExpansionDialog(Res.string.settings_recovery_kit, dismiss, task, dismissible = code == null && !task.busy) {
        Text(stringResource(if (fingerprint == null) Res.string.exp_inactive else Res.string.exp_active))
        fingerprint?.let { Text(stringResource(Res.string.exp_fingerprint, it)) }
        val visible = code
        if (visible == null) {
            PanelButton(Res.string.exp_generate_kit, !task.busy && fingerprint == null) {
                task.run(event = ExpansionEvent.RecoveryGenerated) {
                    val generated = controller.generate()
                    try {
                        services.requireCurrent()
                        code = generated
                    } finally {
                        if (code !== generated) generated.clear()
                    }
                    fingerprint = controller.fingerprint()
                }
            }
            RecoveryActiveActions(controller, input, task, fingerprint != null) { fingerprint = null }
        } else {
            RecoveryCode(visible, services, task) {
                visible.clear()
                code = null
            }
        }
    }
}

@Composable
private fun RecoveryCode(
    code: SensitiveText,
    services: LiveExpansionPanels,
    task: PanelTask,
    acknowledge: () -> Unit,
) {
    Text(stringResource(Res.string.live_recovery_warning))
    Text(
        text = code.toStringUnsafe(),
        style = MaterialTheme.typography.bodyMedium.copy(
            fontFamily = FontFamily.Monospace,
            textDirection = TextDirection.Ltr,
        ),
    )
    PanelButton(Res.string.action_copy, !task.busy) {
        task.run {
            services.copySensitive(code.toStringUnsafe())
            task.notify(Res.string.action_copy_success)
        }
    }
    PanelButton(Res.string.live_recovery_ack, !task.busy, acknowledge)
}

@Composable
private fun RecoveryActiveActions(
    controller: RecoveryKitController,
    input: SecretInput,
    task: PanelTask,
    active: Boolean,
    revoked: () -> Unit,
) {
    var confirm by remember { mutableStateOf(false) }
    if (active) {
        input.Field(Res.string.live_recovery_code)
        PanelButton(Res.string.exp_verify_kit, !task.busy && input.text.isNotEmpty()) {
            val secret = input.take()
            task.run(secret, ExpansionEvent.RecoveryVerified) {
                if (controller.verify(secret)) {
                    task.notify(Res.string.live_recovery_verified)
                } else {
                    task.notify(Res.string.live_recovery_invalid)
                    error("Recovery verification failed")
                }
            }
        }
        PanelButton(Res.string.live_recovery_revoke, !task.busy) { confirm = true }
    }
    if (confirm) {
        ConfirmExpansionAction(Res.string.live_recovery_revoke, { confirm = false }) {
            confirm = false
            task.run(event = ExpansionEvent.RecoveryRevoked) {
                controller.revoke()
                revoked()
            }
        }
    }
}

@Composable
internal fun EmergencyPanel(controller: EmergencyAccessController, services: LiveExpansionPanels, dismiss: () -> Unit) {
    val task = rememberPanelTask(services)
    var contacts by remember { mutableStateOf(emptyList<EmergencyContact>()) }
    var envelope by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableStateOf(Clock.System.now().toEpochMilliseconds()) }
    LaunchedEffect(contacts.any { it.status == EmergencyStatus.Requested }) {
        if (contacts.any { it.status == EmergencyStatus.Requested }) {
            while (true) {
                now = Clock.System.now().toEpochMilliseconds()
                delay(1.seconds)
            }
        }
    }
    LoadPanel(task) { contacts = controller.contacts() }
    ExpansionDialog(Res.string.settings_emergency_access, dismiss, task) {
        EmergencyEnrollment(task) { key, days ->
            controller.enroll(key, days)
            contacts = controller.contacts()
        }
        contacts.forEach { contact ->
            EmergencyContactRow(contact, now, task) { action ->
                envelope = runEmergencyAction(controller, contact.id, action) ?: envelope
                contacts = controller.contacts()
            }
        }
        envelope?.let { sealed ->
            SelectionContainer { Text(sealed) }
            PanelButton(Res.string.action_copy, !task.busy) { task.run { services.copySensitive(sealed) } }
        }
    }
}

@Composable
private fun EmergencyEnrollment(
    task: PanelTask,
    enroll: suspend (String, Int) -> Unit,
) {
    var key by remember { mutableStateOf("") }
    var days by remember { mutableStateOf("7") }
    PanelInput(key, { key = it.take(256) }, Res.string.item_public_key)
    Spacer(Modifier.height(4.dp))
    PanelInput(days, { days = it.take(2) }, Res.string.exp_waiting)
    PanelButton(Res.string.live_emergency_enroll, !task.busy && key.isNotBlank() && days.toIntOrNull() in 1..30) {
        val waiting = requireNotNull(days.toIntOrNull())
        val recipient = key
        task.run(event = ExpansionEvent.EmergencyEnrolled) {
            enroll(recipient, waiting)
            key = ""
        }
    }
}

@Composable
private fun EmergencyContactRow(
    contact: EmergencyContact,
    now: Long,
    task: PanelTask,
    dispatch: suspend (EmergencyCommand) -> Unit,
) {
    var confirmation by remember(contact.id) { mutableStateOf<EmergencyCommand?>(null) }
    Text(stringResource(Res.string.exp_fingerprint, contact.fingerprint))
    Text(stringResource(contact.status.label))
    contact.remaining(now)?.let { remaining ->
        val hours = remaining.inWholeHours
        val minutes = remaining.inWholeMinutes % 60
        Text(stringResource(Res.string.live_emergency_remaining, hours, minutes, remaining.inWholeSeconds % 60))
    }
    commands(contact, now).forEach { command ->
        PanelButton(command.label, !task.busy) { confirmation = command }
    }
    confirmation?.let { command ->
        ConfirmExpansionAction(command.label, { confirmation = null }) {
            confirmation = null
            task.run(event = command.event) { dispatch(command) }
        }
    }
}

private enum class EmergencyCommand(val label: StringResource, val event: ExpansionEvent) {
    Request(Res.string.live_emergency_request, ExpansionEvent.EmergencyRequested),
    Approve(Res.string.exp_approve, ExpansionEvent.EmergencyApproved),
    Release(Res.string.live_emergency_release, ExpansionEvent.EmergencyApproved),
    Deny(Res.string.exp_deny, ExpansionEvent.EmergencyDenied),
    Cancel(Res.string.live_emergency_cancel, ExpansionEvent.EmergencyCancelled),
    Revoke(Res.string.live_emergency_revoke, ExpansionEvent.EmergencyRevoked),
}

private val EmergencyStatus.label get() = when (this) {
    EmergencyStatus.Enrolled -> Res.string.exp_active
    EmergencyStatus.Requested -> Res.string.live_emergency_pending
    EmergencyStatus.Released -> Res.string.live_emergency_released
    EmergencyStatus.Denied -> Res.string.live_emergency_denied
    EmergencyStatus.Cancelled -> Res.string.live_emergency_cancelled
    EmergencyStatus.Revoked -> Res.string.exp_inactive
}

private fun commands(contact: EmergencyContact, now: Long): List<EmergencyCommand> = when (contact.status) {
    EmergencyStatus.Enrolled -> listOf(EmergencyCommand.Request, EmergencyCommand.Revoke)
    EmergencyStatus.Requested -> listOf(
        if (contact.remaining(now) == kotlin.time.Duration.ZERO) EmergencyCommand.Release else EmergencyCommand.Approve,
        EmergencyCommand.Deny, EmergencyCommand.Cancel, EmergencyCommand.Revoke,
    )
    else -> emptyList()
}

private suspend fun runEmergencyAction(controller: EmergencyAccessController, id: String, command: EmergencyCommand):
    String? = when (command) {
    EmergencyCommand.Request -> controller.request(id).let { null }
    EmergencyCommand.Approve -> controller.release(id, approveNow = true)
    EmergencyCommand.Release -> controller.release(id, approveNow = false)
    EmergencyCommand.Deny -> controller.deny(id).let { null }
    EmergencyCommand.Cancel -> controller.cancel(id).let { null }
    EmergencyCommand.Revoke -> controller.revoke(id).let { null }
}
