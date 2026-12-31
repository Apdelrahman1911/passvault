package com.passvault.feature.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.EditorialActionRow
import com.passvault.core.designsystem.components.EditorialBadge
import com.passvault.core.designsystem.components.EditorialChoice
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.EditorialRowDivider
import com.passvault.core.designsystem.components.EditorialSectionLabel
import com.passvault.core.designsystem.components.PassVaultAdaptiveSheetDialog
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
    onOpenMcpAccess: (() -> Unit)? = null,
) {
    val consent = remember(actions) { EndpointConsent() }
    EditorialSectionLabel(stringResource(Res.string.dev_integrations))
    EditorialPanel(Modifier.fillMaxWidth()) {
        ToolStatus(Res.string.exp_ssh, state.sshActive)
        state.keys.forEach { (fingerprint, policy) ->
            Text(fingerprint)
            if (actions != null) EditorialChoice(policy, KeyPolicy.entries, { stringResource(it.title) }) {
                actions.setKeyPolicy(fingerprint, it)
            }
        }
        ToolStatus(Res.string.exp_cli, state.cliInstalled)
        SetupCommand("passvault-cli status")
        ToolStatus(Res.string.exp_git, state.helperConfigured)
        SetupCommand("git config --local credential.helper '!passvault-cli git-credential'")
    }
    LocalServicesSection(state, actions, consent, onOpenMcpAccess)
    if (onOpenDevVaultProfiles != null || actions == null) {
        EditorialSectionLabel(stringResource(Res.string.dev_profiles))
        EditorialPanel(Modifier.fillMaxWidth()) {
            onOpenDevVaultProfiles?.let {
                EditorialActionRow(Icons.Default.Terminal, stringResource(Res.string.settings_dev_vault_profiles), it)
            }
            if (actions == null) {
                Text(
                    stringResource(Res.string.exp_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    EndpointDialog(consent, actions, state)
}

@Composable
private fun LocalServicesSection(
    state: DeveloperState,
    actions: DeveloperActions?,
    consent: EndpointConsent,
    onOpenMcpAccess: (() -> Unit)?,
) {
    EditorialSectionLabel(stringResource(Res.string.dev_services))
    EditorialPanel(Modifier.fillMaxWidth()) {
        onOpenMcpAccess?.let { openMcp ->
            EditorialActionRow(
                Icons.Default.Terminal,
                stringResource(Res.string.mcp_open_settings),
                openMcp,
                modifier = Modifier.testTag("dev.openMcpAccess"),
            )
            EditorialRowDivider()
        }
        Endpoint.entries.forEach { endpoint ->
            if (endpoint == Endpoint.Api) EditorialRowDivider()
            val hint = if (endpoint == Endpoint.Mcp) Res.string.dev_mcp_hint else Res.string.dev_api_hint
            SettingsToggleRow(
                label = stringResource(endpoint.title),
                subtitle = stringResource(hint),
                checked = endpoint in state.endpoints,
                role = Role.Switch,
                enabled = actions != null,
                modifier = Modifier.testTag("dev." + endpoint.name),
            ) {
                if (it) consent.request(endpoint) else actions?.setEndpoint(endpoint, false)
            }
        }
    }
}

@Composable
private fun EndpointDialog(consent: EndpointConsent, actions: DeveloperActions?, state: DeveloperState) {
    consent.pending?.let { endpoint ->
        PassVaultAdaptiveSheetDialog(
            onDismissRequest = { consent.request(null) },
            title = stringResource(endpoint.title),
            confirmAction = {
                TextButton(
                    onClick = { consent.confirm(actions) },
                    enabled = consent.acknowledged && state.auditActive,
                ) { Text(stringResource(Res.string.exp_confirm)) }
            },
            dismissAction = {
                TextButton(onClick = { consent.request(null) }) {
                    Text(stringResource(Res.string.exp_cancel))
                }
            },
        ) {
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
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(
                command,
                modifier = Modifier.padding(12.dp),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
            )
        }
    }
}

@Composable
private fun ToolStatus(title: StringResource, active: Boolean) {
    val status = if (active) Res.string.exp_active else Res.string.exp_inactive
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        EditorialBadge(stringResource(status), active)
    }
}
