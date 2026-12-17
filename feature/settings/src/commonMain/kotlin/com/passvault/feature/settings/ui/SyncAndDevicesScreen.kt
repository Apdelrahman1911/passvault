package com.passvault.feature.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import io.github.apdelrahman1911.nativecmpkit.ui.dialog.AdaptiveAlertDialog
import io.github.apdelrahman1911.nativecmpkit.ui.dialog.uikit.AlertDialogIosActionStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.EditorialActionRow
import com.passvault.core.designsystem.components.EditorialBadge
import com.passvault.core.designsystem.components.EditorialChoice
import com.passvault.core.designsystem.components.EditorialIconTile
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.EditorialSectionLabel
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

enum class SyncProvider(val title: @Composable () -> String) {
    Off({ stringResource(Res.string.exp_off) }), Lan({ stringResource(Res.string.exp_lan) }),
    Server({ stringResource(Res.string.exp_host) }), WebDav({ "WebDAV" }), Drive({ "Google Drive" }),
    ICloud({ "iCloud" }), Dropbox({ "Dropbox" }),
}

enum class SyncResolution(val title: StringResource) {
    Local(Res.string.exp_local), Remote(Res.string.exp_remote), Both(Res.string.exp_both),
}

data class SyncDevice(
    val id: String,
    val name: String,
    val platform: String,
    val lastSync: String,
    val fingerprint: String,
)

data class SyncDeviceState(
    val provider: SyncProvider = SyncProvider.Off,
    val supported: Set<SyncProvider> = setOf(SyncProvider.Off),
    val devices: List<SyncDevice> = emptyList(),
    val conflictId: String? = null,
    val envelopeSealed: Boolean = false,
)

interface SyncDeviceActions {
    fun select(provider: SyncProvider)
    fun pair()
    fun revoke(id: String)
    fun resolve(id: String, resolution: SyncResolution)
}

@Composable
fun SyncAndDevicesScreen(
    state: SyncDeviceState,
    actions: SyncDeviceActions?,
    onOpenEncryptedSharing: (() -> Unit)? = null,
    providerControls: (@Composable () -> Unit)? = null,
    shareControls: (@Composable () -> Unit)? = null,
) {
    EditorialSectionLabel(stringResource(Res.string.sync_provider_title))
    EditorialPanel(Modifier.fillMaxWidth()) {
        if (providerControls == null) ProviderControls(state, actions) else providerControls()
    }
    EditorialSectionLabel(stringResource(Res.string.exp_devices))
    EditorialPanel(Modifier.fillMaxWidth()) {
        if (state.devices.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                EditorialIconTile(Icons.Default.Devices)
                Text(stringResource(Res.string.exp_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DeviceActions(state, actions)
    }
    EditorialPanel(Modifier.fillMaxWidth()) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            EditorialIconTile(Icons.Default.Lock)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(Res.string.exp_envelope), style = MaterialTheme.typography.titleSmall)
                EditorialBadge(
                    stringResource(if (state.envelopeSealed) Res.string.exp_sealed else Res.string.exp_idle),
                    state.envelopeSealed,
                )
            }
        }
        onOpenEncryptedSharing?.let {
            EditorialActionRow(Icons.Default.Lock, stringResource(Res.string.settings_encrypted_sharing), it)
        }
        shareControls?.invoke()
    }
}

@Composable
private fun ProviderControls(state: SyncDeviceState, actions: SyncDeviceActions?) {
    var selected by remember(state.provider) { mutableStateOf(state.provider) }
    EditorialChoice(selected, SyncProvider.entries, { it.title() }) { selected = it }
    val available = selected in state.supported
    EditorialBadge(stringResource(if (available) Res.string.exp_available else Res.string.exp_unavailable), available)
    Button(
        onClick = { actions?.select(selected) },
        enabled = available && actions != null && selected != state.provider,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(Res.string.exp_confirm)) }
}

@Composable
private fun DeviceActions(state: SyncDeviceState, actions: SyncDeviceActions?) {
    if (state.provider == SyncProvider.Lan) Action(Res.string.exp_pair, actions != null) { actions?.pair() }
    state.devices.forEach { device -> DeviceCard(device, actions) }
    state.conflictId?.let { id ->
        Text(stringResource(Res.string.exp_conflict))
        SyncResolution.entries.forEach { choice ->
            Action(choice.title, actions != null) { actions?.resolve(id, choice) }
        }
    }
}

@Composable
private fun DeviceCard(device: SyncDevice, actions: SyncDeviceActions?) {
    var confirming by remember(device.id) { mutableStateOf(false) }
    EditorialPanel(
        Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        contentPadding = PaddingValues(12.dp),
    ) {
        Text(device.name + " · " + device.platform, style = MaterialTheme.typography.titleSmall)
        Text(stringResource(Res.string.exp_last_sync, device.lastSync))
        Text(stringResource(Res.string.exp_fingerprint, device.fingerprint))
        Action(Res.string.exp_revoke, actions != null) { confirming = true }
    }
    if (confirming) AdaptiveAlertDialog(
        onConfirm = { confirming = false; actions?.revoke(device.id) },
        onDismiss = { confirming = false },
        confirmText = stringResource(Res.string.exp_revoke),
        dismissText = stringResource(Res.string.exp_cancel),
        title = stringResource(Res.string.exp_revoke),
        text = device.name + " · " + device.fingerprint,
        iosConfirmButtonStyle = AlertDialogIosActionStyle.Destructive,
        iosDismissButtonStyle = AlertDialogIosActionStyle.Cancel,
        materialConfirmButton = { Action(Res.string.exp_revoke) { confirming = false; actions?.revoke(device.id) } },
        materialDismissButton = { Action(Res.string.exp_cancel) { confirming = false } },
    )
}
