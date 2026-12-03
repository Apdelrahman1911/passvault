package com.passvault.desktop.provider

import com.passvault.provider.ProviderPort
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Only the vault ports already unlocked by the desktop process may appear in the broker. */
internal class DesktopBrokerSessions(
    private val defaultPort: () -> ProviderPort?,
    private val additionalPorts: suspend () -> List<ProviderPort> = { emptyList() },
) {
    constructor(defaultPort: ProviderPort, additionalPorts: suspend () -> List<ProviderPort> = { emptyList() }) :
        this({ defaultPort }, additionalPorts)

    suspend fun open(isConnected: () -> Boolean = { true }): Binding? {
        val selected = defaultPort()?.let { unlocked(it) } ?: return null
        val vaults = (listOf(selected) + additionalPorts().mapNotNull { unlocked(it) }).distinctBy { it.id }.take(100)
        return Binding(selected.id, vaults, isConnected).takeIf { it.isCurrent() }
    }

    private suspend fun unlocked(port: ProviderPort): Vault? {
        val generation = port.session() ?: return null
        val vault = Vault(port, port.vaultId(), generation, port.vaultName())
        return vault.takeIf { it.isCurrent() }
    }

    internal class Vault(
        val port: ProviderPort, val id: String, val generation: String, val name: String,
    ) {
        suspend fun isCurrent(): Boolean = port.session() == generation && port.vaultId() == id &&
            port.session() == generation
    }

    internal class Binding(
        private val defaultId: String,
        private val vaults: List<Vault>,
        private val isConnected: () -> Boolean,
    ) : AutoCloseable {
        val client = UUID.randomUUID().toString()
        private val default = vaults.first()
        private val closed = AtomicBoolean()
        val primaryId get() = defaultId

        suspend fun isCurrent(): Boolean = !closed.get() && isConnected() && default.isCurrent()

        suspend fun available(): List<Vault> = vaults.filter { it.isCurrent() }

        suspend fun select(id: String): Vault {
            check(isCurrent())
            return requireNotNull(vaults.firstOrNull { it.id == id.ifEmpty { defaultId } && it.isCurrent() })
        }

        fun revokeLeases() = vaults.forEach { it.port.revoke(client) }

        override fun close() {
            if (closed.compareAndSet(false, true)) revokeLeases()
        }

        override fun toString() = "DesktopBrokerSessions.Binding([REDACTED])"
    }
}
