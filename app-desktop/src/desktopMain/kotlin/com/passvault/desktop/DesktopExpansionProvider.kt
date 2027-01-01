package com.passvault.desktop

import com.passvault.core.devtools.FileAuditTrail
import com.passvault.core.domain.model.SessionId
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.feature.settings.ui.DeveloperActions
import com.passvault.feature.settings.ui.DeveloperState
import com.passvault.feature.settings.ui.Endpoint
import com.passvault.feature.settings.ui.EndpointGrant
import com.passvault.feature.settings.ui.KeyPolicy
import com.passvault.feature.settings.ui.McpAccessState
import com.passvault.shared.navigation.adapters.ExpansionBindings
import com.passvault.shared.navigation.adapters.PlatformExpansionProvider
import java.awt.Window
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class DesktopExpansionProvider(
    private val host: DesktopDeveloperToolsHost,
    private val selected: () -> Pair<VaultRepository, DesktopVaultOperations>?,
    private val mcpController: DesktopMcpAccessController? = null,
    private val audit: () -> FileAuditTrail,
) : PlatformExpansionProvider {
    var owner: Window? = null

    override fun observe(session: SessionId) = flow {
        coroutineScope {
            val expected = VaultSessionState.Unlocked(session)
            val trail = withContext(Dispatchers.IO) { runCatching(audit).getOrNull() }
            mcpController?.refresh()
            var configuration: Job? = null
            val actions = object : DeveloperActions {
                override fun setEndpoint(endpoint: Endpoint, enabled: Boolean) {
                    if (endpoint != Endpoint.Api || configuration?.isActive == true || !host.isCurrent(expected)) return
                    val window = owner ?: return
                    configuration = launch {
                        val (vault, operations) = selected() ?: return@launch
                        if (host.isCurrent(expected)) {
                            configureLocalApi(
                                window, expected, host, vault, operations, enabled, trail?.snapshot()?.size,
                            )
                        }
                    }
                }

                override fun setKeyPolicy(fingerprint: String, policy: KeyPolicy) = Unit
            }
            val mcpFlow = mcpController?.state ?: flowOf(McpAccessState())
            combine(host.status, mcpFlow) { status, mcpState ->
                val running = status?.takeIf { it.session == expected && host.isCurrent(expected) }
                ExpansionBindings(
                    developer = developerState(running, trail != null),
                    developerActions = actions,
                    mcp = mcpState,
                    mcpActions = mcpController,
                )
            }.collect { emit(it) }
        }
    }
}

private fun developerState(status: LocalApiStatus?, auditAvailable: Boolean) = DeveloperState(
    grants = status?.let {
        val items = it.items.ifEmpty { listOf("—") }
        mapOf(Endpoint.Api to items.map { item ->
            EndpointGrant(DesktopDeveloperToolsHost.CLIENT, it.vault, item, "TLS")
        })
    }.orEmpty(),
    endpoints = if (status == null) emptySet() else setOf(Endpoint.Api),
    auditActive = auditAvailable,
)
