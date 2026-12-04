package com.passvault.feature.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
) {
    var selected by remember(state.provider) { mutableStateOf(state.provider) }
    Choice(selected, SyncProvider.entries, { it.title() }) { selected = it }
    val available = selected in state.supported
    Text(stringResource(if (available) Res.string.exp_available else Res.string.exp_unavailable))
    Action(Res.string.exp_confirm, available && actions != null && selected != state.provider) {
        actions?.select(selected)
    }
    if (state.provider == SyncProvider.Lan) Action(Res.string.exp_pair, actions != null) { actions?.pair() }
    Text(stringResource(Res.string.exp_devices), style = MaterialTheme.typography.titleMedium)
    if (state.devices.isEmpty()) Text(stringResource(Res.string.exp_empty))
    state.devices.forEach { device -> DeviceCard(device, actions) }
    state.conflictId?.let { id ->
        Text(stringResource(Res.string.exp_conflict))
        SyncResolution.entries.forEach { choice ->
            Action(choice.title, actions != null) { actions?.resolve(id, choice) }
        }
    }
    Text(stringResource(Res.string.exp_envelope))
    Text(stringResource(if (state.envelopeSealed) Res.string.exp_sealed else Res.string.exp_idle))
    onOpenEncryptedSharing?.let { Action(Res.string.settings_encrypted_sharing, click = it) }
}

@Composable
private fun DeviceCard(device: SyncDevice, actions: SyncDeviceActions?) {
    var confirming by remember(device.id) { mutableStateOf(false) }
    Card {
        Column(Modifier.padding(16.dp)) {
            Text(device.name + " · " + device.platform)
            Text(stringResource(Res.string.exp_last_sync, device.lastSync))
            Text(stringResource(Res.string.exp_fingerprint, device.fingerprint))
            Action(Res.string.exp_revoke, actions != null) { confirming = true }
        }
    }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text(stringResource(Res.string.exp_revoke)) },
        text = { Text(device.name + " · " + device.fingerprint) },
        confirmButton = { Action(Res.string.exp_revoke) { confirming = false; actions?.revoke(device.id) } },
        dismissButton = { Action(Res.string.exp_cancel) { confirming = false } },
    )
}
