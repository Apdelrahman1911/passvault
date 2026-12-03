package com.passvault.desktop

import com.passvault.core.devtools.localapi.LocalApi
import com.passvault.core.domain.model.VaultSessionState
import java.net.InetSocketAddress
import java.security.PublicKey
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal class LocalApiEnrollment(
    val tls: SSLContext,
    val key: PublicKey,
    val vault: String,
    val items: List<String>,
) {
    override fun toString() = "LocalApiEnrollment([REDACTED])"
}

internal class DesktopDeveloperToolsHost(states: Flow<VaultSessionState>, scope: CoroutineScope) : AutoCloseable {
    // Enabling requires a synchronous snapshot of the authoritative repository state.
    private val snapshot = states as? StateFlow<VaultSessionState>
    private var closed = false
    private var bound: VaultSessionState.Unlocked? = null
    private var api: LocalApi? = null
    private var address: InetSocketAddress? = null

    private val observer = scope.launch(Dispatchers.Unconfined) {
        try {
            states.collect { state ->
                synchronized(this@DesktopDeveloperToolsHost) {
                    if (bound != state) disable()
                }
            }
        } finally {
            synchronized(this@DesktopDeveloperToolsHost) {
                closed = true
                disable()
            }
        }
    }

    @Synchronized
    fun endpoint(): InetSocketAddress? = address

    fun enable(
        session: VaultSessionState.Unlocked,
        enrollment: LocalApiEnrollment,
        approve: () -> Boolean,
    ): InetSocketAddress? {
        if (!canEnable(session)) return null
        return try {
            if (approve()) startApproved(session, enrollment) else null
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    private fun startApproved(session: VaultSessionState.Unlocked, enrollment: LocalApiEnrollment): InetSocketAddress? {
        if (!canEnable(session)) return null
        val listener = LocalApi(BROKER, enabled = true)
        return try {
            listener.register(CLIENT, enrollment.key, enrollment.vault, enrollment.items)
            val endpoint = listener.start("127.0.0.1", enrollment.tls)
            if (snapshot?.value != session) {
                listener.close()
                null
            } else {
                bound = session
                api = listener
                address = endpoint
                endpoint
            }
        } catch (_: Exception) {
            listener.close()
            null
        }
    }

    @Synchronized
    private fun canEnable(session: VaultSessionState.Unlocked) =
        !closed && observer.isActive && api == null && snapshot?.value == session

    @Synchronized
    fun disable() {
        api?.close()
        api = null
        address = null
        bound = null
    }

    @Synchronized
    override fun close() {
        closed = true
        disable()
        observer.cancel()
    }

    override fun toString() = "DesktopDeveloperToolsHost([REDACTED])"

    companion object {
        const val BROKER = "desktop"
        const val CLIENT = "cli"
    }
}
