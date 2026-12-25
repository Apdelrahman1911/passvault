package com.passvault.shared.expansion

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Button
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import com.passvault.core.designsystem.components.EditorialBadge
import com.passvault.core.designsystem.components.EditorialChoice
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.feature.settings.ui.SyncProvider
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Instant

/** Place alongside SyncAndDevicesScreen; the screen owns device and conflict actions. */
@Composable
internal fun LiveSyncControls(
    controller: LiveSyncDevicesController,
    copySensitive: suspend (String) -> Unit,
) {
    val details by controller.status.collectAsState()
    val devices by controller.state.collectAsState()
    val issuedGrant by controller.lastIssuedGrant.collectAsState()
    LaunchedEffect(controller) { controller.refresh() }
    var provider by remember(details.provider) { mutableStateOf(details.provider) }
    var endpoint by remember(details.endpoint) { mutableStateOf(details.endpoint) }
    var namespace by remember(details.namespace) { mutableStateOf(details.namespace) }
    var peerCard by remember { mutableStateOf("") }
    var incomingGrant by remember { mutableStateOf("") }
    val token = rememberSecretInput()
    val working = details.status == SyncStatus.Working
    EditorialChoice(provider, devices.supported.sortedBy { it.ordinal }, { it.title() }) { provider = it }
    ShowSyncStatus(details)
    if (provider != SyncProvider.Off) {
        PanelInput(endpoint, { endpoint = it.take(1024) }, Res.string.item_endpoint)
        PanelInput(namespace, { namespace = it.take(128) }, Res.string.live_sync_namespace)
        if (provider == SyncProvider.Server && controller.requiresServerToken) {
            token.Field(Res.string.live_sync_token)
        }
    }
    val trimmedEndpoint = endpoint.trim()
    val trimmedNamespace = namespace.trim()
    val valid = canSaveSync(
        provider, trimmedEndpoint, trimmedNamespace,
        controller.requiresServerToken, token.text.isNotBlank(),
    )
    LiveSyncActionRow(
        working = working,
        valid = valid,
        canSyncNow = details.provider != SyncProvider.Off,
        onSave = {
            controller.configure(provider, trimmedEndpoint, trimmedNamespace, token.text.trim())
            token.clear()
        },
        onSyncNow = { controller.syncNow() },
    )
    if (controller.canManageMembership) {
        LiveSyncPairingDisclosure(
            controller = controller,
            copySensitive = copySensitive,
            details = details,
            working = working,
            peerCard = peerCard,
            onPeerCard = { peerCard = it },
            incomingGrant = incomingGrant,
            onIncomingGrant = { incomingGrant = it },
            issuedGrant = issuedGrant,
        )
    }
}

@Composable
private fun LiveSyncActionRow(
    working: Boolean,
    valid: Boolean,
    canSyncNow: Boolean,
    onSave: () -> Unit,
    onSyncNow: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
            enabled = !working && valid,
            onClick = onSave,
        ) { Text(stringResource(Res.string.action_save)) }
        OutlinedButton(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
            enabled = !working && canSyncNow,
            border = BorderStroke(
                1.dp,
                if (!working && canSyncNow) {
                    MaterialTheme.colorScheme.outline
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                },
            ),
            onClick = onSyncNow,
        ) { Text(stringResource(Res.string.live_sync_now)) }
    }
}

@Composable
private fun LiveSyncPairingDisclosure(
    controller: LiveSyncDevicesController,
    copySensitive: suspend (String) -> Unit,
    details: SyncDetails,
    working: Boolean,
    peerCard: String,
    onPeerCard: (String) -> Unit,
    incomingGrant: String,
    onIncomingGrant: (String) -> Unit,
    issuedGrant: String?,
) {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(Res.string.sync_pairing_options))
    }
    if (expanded) {
        LiveSyncPairingControls(
            controller = controller,
            copySensitive = copySensitive,
            details = details,
            working = working,
            peerCard = peerCard,
            onPeerCard = onPeerCard,
            incomingGrant = incomingGrant,
            onIncomingGrant = onIncomingGrant,
            issuedGrant = issuedGrant,
        )
    }
}

@Composable
private fun LiveSyncPairingControls(
    controller: LiveSyncDevicesController,
    copySensitive: suspend (String) -> Unit,
    details: SyncDetails,
    working: Boolean,
    peerCard: String,
    onPeerCard: (String) -> Unit,
    incomingGrant: String,
    onIncomingGrant: (String) -> Unit,
    issuedGrant: String?,
) {
    val scope = rememberCoroutineScope()
    if (controller.localPairingCard.isNotEmpty()) {
        PanelButton(Res.string.live_share_copy_identity, !working) {
            scope.launch { runCatching { copySensitive(controller.localPairingCard) } }
        }
    }
    if (details.provider in setOf(SyncProvider.Server, SyncProvider.WebDav)) {
        PanelInput(peerCard, { onPeerCard(it.take(512)) }, Res.string.live_share_identity)
        PanelButton(Res.string.live_sync_register, !working && peerCard.isNotBlank()) {
            controller.pairWithCard(peerCard.trim())
            onPeerCard("")
        }
    }
    issuedGrant?.let { grant ->
        PanelButton(Res.string.action_copy, !working) {
            scope.launch { runCatching { copySensitive(grant) } }
        }
    }
    PanelInput(incomingGrant, { onIncomingGrant(it.take(65_536)) }, Res.string.live_share_import)
    PanelButton(Res.string.live_share_import, !working && incomingGrant.isNotBlank()) {
        controller.joinWithGrant(incomingGrant.trim())
        onIncomingGrant("")
    }
}

@Composable
private fun ShowSyncStatus(details: SyncDetails) {
    val statusResource = when (details.status) {
        SyncStatus.Idle -> Res.string.exp_available
        SyncStatus.Working -> Res.string.live_sync_working
        SyncStatus.UpToDate -> Res.string.live_ok
        SyncStatus.Conflict -> Res.string.exp_conflict
        SyncStatus.Failed -> Res.string.live_failed
    }
    EditorialBadge(stringResource(statusResource), details.status != SyncStatus.Failed)
    details.lastSync?.let {
        Text(stringResource(Res.string.exp_last_sync, Instant.fromEpochMilliseconds(it).toString()))
    }
}

private fun canSaveSync(
    provider: SyncProvider,
    endpoint: String,
    namespace: String,
    serverToken: Boolean,
    tokenProvided: Boolean,
): Boolean =
    validSyncEndpoint(provider, endpoint) && (provider == SyncProvider.Off || validSyncNamespace(namespace)) &&
        (!serverToken || provider != SyncProvider.Server || (namespace.length in 16..128 && tokenProvided))
