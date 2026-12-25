package com.passvault.shared.expansion

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import io.github.nativra.ui.progress.AdaptiveCircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.platform.projectDialogTestTags
import com.passvault.core.designsystem.theme.VaultShapes
import com.passvault.core.domain.model.SensitiveText
import com.passvault.shared.navigation.adapters.ExpansionPanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Construct per unlocked session. Pass null only for a capability the host cannot implement. */
internal class LiveExpansionPanels(
    val requireCurrent: suspend () -> Unit,
    val copySensitive: suspend (String) -> Unit,
    val recovery: RecoveryKitController? = null,
    val emergency: EmergencyAccessController? = null,
    val audit: ExpansionAudit? = null,
    val backups: ScheduledBackupController? = null,
    val sharing: EncryptedSharing? = null,
    val profiles: DeveloperProfiles? = null,
    val authentication: ExpansionAuthentication? = null,
)

internal fun buildLiveExpansionPanels(
    services: LiveExpansionPanels,
): Map<ExpansionPanel, @Composable (dismiss: () -> Unit) -> Unit> = buildMap {
    services.recovery?.let { controller ->
        put(ExpansionPanel.RecoveryKit) { dismiss ->
            RecoveryPanel(controller, services, dismiss)
            ExpansionAuthenticationPrompt(services.authentication)
        }
    }
    services.emergency?.let { controller ->
        put(ExpansionPanel.EmergencyAccess) { dismiss ->
            EmergencyPanel(controller, services, dismiss)
            ExpansionAuthenticationPrompt(services.authentication)
        }
    }
    services.audit?.let { controller ->
        put(ExpansionPanel.AuditLog) { dismiss ->
            AuditPanel(controller, services, dismiss)
        }
    }
    services.backups?.let { controller ->
        put(ExpansionPanel.ScheduledBackups) { dismiss ->
            BackupPanel(controller, services, dismiss)
        }
    }
    services.sharing?.let { controller ->
        put(ExpansionPanel.EncryptedSharing) { dismiss ->
            SharingPanel(controller, services, dismiss)
        }
    }
    services.profiles?.let { controller ->
        put(ExpansionPanel.DeveloperVaultProfiles) { dismiss ->
            ProfilesPanel(controller, services, dismiss)
        }
    }
}

@Composable
internal fun ExpansionDialog(
    title: StringResource,
    dismiss: () -> Unit,
    task: PanelTask,
    dismissible: Boolean = !task.busy,
    content: @Composable ColumnScope.() -> Unit,
) {
    AlertDialog(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp).projectDialogTestTags(),
        onDismissRequest = { if (dismissible) dismiss() },
        title = { Text(stringResource(title)) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (task.busy) AdaptiveCircularProgressIndicator()
                task.message?.let { Text(stringResource(it)) }
                content()
            }
        },
        confirmButton = {
            TextButton(onClick = dismiss, enabled = dismissible) {
                Text(stringResource(Res.string.action_close))
            }
        },
    )
}

@Composable
internal fun PanelButton(label: StringResource, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        border = BorderStroke(
            1.dp,
            if (enabled) {
                MaterialTheme.colorScheme.outline
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
    ) { Text(stringResource(label)) }
}

@Composable
internal fun PanelInput(value: String, change: (String) -> Unit, label: StringResource, multiLine: Boolean = false) {
    OutlinedTextField(
        value, change, modifier = Modifier.fillMaxWidth(), singleLine = !multiLine, maxLines = 6,
        shape = VaultShapes.InputField,
        label = { Text(stringResource(label)) },
    )
}

@Composable
internal fun rememberPanelTask(services: LiveExpansionPanels): PanelTask {
    val scope = rememberCoroutineScope()
    return remember(services, scope) { PanelTask(scope, services) }
}

@Composable
internal fun LoadPanel(task: PanelTask, load: suspend () -> Unit) {
    LaunchedEffect(task) { task.run(operation = load) }
}

internal class PanelTask(private val scope: CoroutineScope, private val services: LiveExpansionPanels) {
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf<StringResource?>(null)
        private set

    @Suppress("TooGenericExceptionCaught") // Never expose exceptions from secret-bearing input, crypto, or storage.
    fun run(
        secret: SensitiveText? = null,
        event: ExpansionEvent? = null,
        operation: suspend () -> Unit,
    ) {
        if (busy) {
            secret?.clear()
            return
        }
        busy = true
        message = null
        val job = scope.launch {
            try {
                services.requireCurrent()
                perform(event, operation)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (message == null) message = Res.string.error_state_message
            } finally {
                secret?.clear()
                busy = false
            }
        }
        job.invokeOnCompletion { secret?.clear() }
    }

    fun notify(resource: StringResource) {
        message = resource
    }

    @Suppress("TooGenericExceptionCaught") // Capture an operation's redacted failure without swallowing cancellation.
    private suspend fun perform(event: ExpansionEvent?, operation: suspend () -> Unit) {
        try {
            operation()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            event?.let { services.audit?.record(it, AuditOutcome.Failed) }
            throw failure
        }
        event?.let { services.audit?.record(it, AuditOutcome.Succeeded) }
    }
}

internal class SecretInput {
    var text by mutableStateOf("")
        private set

    fun set(value: String) {
        text = value.take(MAX_LENGTH)
    }

    fun take(): SensitiveText = SensitiveText.from(text).also { clear() }

    fun clear() {
        text = ""
    }

    private companion object {
        const val MAX_LENGTH = 1024
    }
}

@Composable
internal fun rememberSecretInput(): SecretInput {
    val input = remember { SecretInput() }
    DisposableEffect(input) { onDispose { input.clear() } }
    return input
}

@Composable
internal fun SecretInput.Field(label: StringResource) {
    SecureTextField(text, ::set, modifier = Modifier.fillMaxWidth(), label = stringResource(label))
}
