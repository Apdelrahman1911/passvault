package com.passvault.desktop.provider

import com.passvault.provider.ProviderPort

/** Vault binding for an IPC connection. Authentication and client enrollment belong to the transport. */
internal class DesktopBrokerSessions(private val port: ProviderPort) {
    suspend fun open(): Binding? {
        val generation = port.session() ?: return null
        val vault = port.vaultId()
        return Binding(generation, vault).takeIf { it.isCurrent() }
    }

    inner class Binding internal constructor(val generation: String, private val vault: String) {
        suspend fun isCurrent(): Boolean =
            port.session() == generation && port.vaultId() == vault && port.session() == generation

        override fun toString() = "DesktopBrokerSessions.Binding([REDACTED])"
    }
}
