package com.passvault.shared.expansion

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.feature.settings.ui.SyncProvider
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Instant

/** Place alongside SyncAndDevicesScreen; the screen owns device and conflict actions. */
@Composable
internal fun LiveSyncControls(controller: LiveSyncDevicesController) {
    val details by controller.status.collectAsState()
    val devices by controller.state.collectAsState()
    LaunchedEffect(controller) { controller.refresh() }
    var provider by remember(details.provider) { mutableStateOf(details.provider) }
    var endpoint by remember(details.endpoint) { mutableStateOf(details.endpoint) }
    var namespace by remember(details.namespace) { mutableStateOf(details.namespace) }
    val token = rememberSecretInput()
    val working = details.status == SyncStatus.Working
    PanelChoice(provider.title(), devices.supported.sortedBy { it.ordinal }, { it.title() }) { provider = it }
    if (provider != SyncProvider.Off) {
        PanelInput(endpoint, { endpoint = it.take(1024) }, Res.string.item_endpoint)
        PanelInput(namespace, { namespace = it.take(128) }, Res.string.live_sync_namespace)
        if (provider == SyncProvider.Server && controller.requiresServerToken) {
            token.Field(Res.string.live_sync_token)
        }
    }
    val valid = canSaveSync(provider, endpoint, namespace, controller.requiresServerToken)
    PanelButton(Res.string.action_save, !working && valid) {
        controller.configure(provider, endpoint, namespace, token.text)
        token.clear()
    }
    PanelButton(Res.string.live_sync_now, !working && details.provider != SyncProvider.Off) { controller.syncNow() }
    if (controller.canManageMembership && details.provider in setOf(SyncProvider.Server, SyncProvider.WebDav)) {
        PanelButton(Res.string.live_sync_register, !working) { controller.pair() }
    }
    ShowSyncStatus(details)
}

@Composable
private fun ShowSyncStatus(details: SyncDetails) {
    val statusResource = when (details.status) {
        SyncStatus.Idle -> null
        SyncStatus.Working -> Res.string.live_sync_working
        SyncStatus.UpToDate -> Res.string.live_ok
        SyncStatus.Conflict -> Res.string.exp_conflict
        SyncStatus.Failed -> Res.string.live_failed
    }
    statusResource?.let { Text(stringResource(it)) }
    details.lastSync?.let {
        Text(stringResource(Res.string.exp_last_sync, Instant.fromEpochMilliseconds(it).toString()))
    }
}

private fun canSaveSync(provider: SyncProvider, endpoint: String, namespace: String, serverToken: Boolean): Boolean =
    validSyncEndpoint(provider, endpoint) && (provider == SyncProvider.Off || validSyncNamespace(namespace)) &&
        (!serverToken || provider != SyncProvider.Server || namespace.length in 16..128)
