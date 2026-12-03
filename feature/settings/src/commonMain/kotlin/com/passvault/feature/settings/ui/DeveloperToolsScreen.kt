package com.passvault.feature.settings.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

enum class Endpoint(val title: StringResource) { Mcp(Res.string.exp_mcp), Api(Res.string.exp_api) }
enum class KeyPolicy(val title: StringResource) { EveryUse(Res.string.exp_always), Session(Res.string.exp_session) }

data class EndpointGrant(val clientId: String, val vaultId: String, val itemId: String, val operation: String)

data class DeveloperState(
    val grants: Map<Endpoint, List<EndpointGrant>> = emptyMap(),
    val endpoints: Set<Endpoint> = emptySet(),
    val sshActive: Boolean = false,
    val cliInstalled: Boolean = false,
    val helperConfigured: Boolean = false,
    val keys: Map<String, KeyPolicy> = emptyMap(),
    val auditActive: Boolean = false,
)

interface DeveloperActions {
    fun setEndpoint(endpoint: Endpoint, enabled: Boolean)
    fun setKeyPolicy(fingerprint: String, policy: KeyPolicy)
}

class EndpointConsent {
    var pending by mutableStateOf<Endpoint?>(null)
        private set
    var acknowledged by mutableStateOf(false)
        private set

    fun request(endpoint: Endpoint?) {
        pending = endpoint
        acknowledged = false
    }

    fun acknowledge(value: Boolean) { acknowledged = pending != null && value }

    fun confirm(actions: DeveloperActions?) {
        val endpoint = pending ?: return
        if (acknowledged && actions != null) {
            request(null)
            actions.setEndpoint(endpoint, true)
        }
    }
}

@Composable
fun DeveloperToolsScreen(
    state: DeveloperState,
    actions: DeveloperActions?,
    onOpenDevVaultProfiles: (() -> Unit)? = null,
) {
    val consent = remember(actions) { EndpointConsent() }
    ToolStatus(Res.string.exp_ssh, state.sshActive)
    state.keys.forEach { (fingerprint, policy) ->
        Text(fingerprint)
        if (actions != null) Choice(policy, KeyPolicy.entries, { stringResource(it.title) }) {
            actions.setKeyPolicy(fingerprint, it)
        }
    }
    ToolStatus(Res.string.exp_cli, state.cliInstalled)
    SetupCommand("passvault-cli status")
    ToolStatus(Res.string.exp_git, state.helperConfigured)
    SetupCommand("git config --local credential.helper '!passvault-cli git-credential'")
    Endpoint.entries.forEach { endpoint ->
        SettingsToggleRow(
            label = stringResource(endpoint.title),
            checked = endpoint in state.endpoints,
            role = Role.Switch,
            enabled = actions != null,
            modifier = Modifier.testTag("dev." + endpoint.name),
        ) {
            if (it) consent.request(endpoint) else actions?.setEndpoint(endpoint, false)
        }
    }
    onOpenDevVaultProfiles?.let { Action(Res.string.settings_dev_vault_profiles, click = it) }
    if (actions == null) Text(stringResource(Res.string.exp_unavailable))
    consent.pending?.let { endpoint ->
        AlertDialog(
            onDismissRequest = { consent.request(null) },
            title = { Text(stringResource(endpoint.title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(Res.string.exp_disclosure))
                    GrantList(state.grants[endpoint].orEmpty())
                    ToolStatus(Res.string.exp_audit, state.auditActive)
                    SettingsToggleRow(
                        label = stringResource(Res.string.exp_ack),
                        checked = consent.acknowledged,
                        role = Role.Checkbox,
                        enabled = actions != null,
                        modifier = Modifier.testTag("dev.ack"),
                        onCheckedChange = consent::acknowledge,
                    )
                }
            },
            confirmButton = {
                Action(Res.string.exp_confirm, consent.acknowledged && state.auditActive) { consent.confirm(actions) }
            },
            dismissButton = { Action(Res.string.exp_cancel) { consent.request(null) } },
        )
    }
}

@Composable
private fun GrantList(grants: List<EndpointGrant>) {
    if (grants.isEmpty()) Text(stringResource(Res.string.exp_no_grants))
    grants.forEach { grant ->
        Text(stringResource(Res.string.exp_scope, grant.clientId, grant.vaultId, grant.itemId, grant.operation))
    }
}

@Composable
private fun SetupCommand(command: String) {
    androidx.compose.foundation.text.selection.SelectionContainer { Text(command) }
}

@Composable
private fun ToolStatus(title: StringResource, active: Boolean) {
    val status = if (active) Res.string.exp_active else Res.string.exp_inactive
    Text(stringResource(title) + " · " + stringResource(status))
}
