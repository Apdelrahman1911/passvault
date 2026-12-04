package com.passvault.desktop

import com.passvault.core.devtools.AuditTrail
import com.passvault.core.devtools.AuditEvent
import com.passvault.core.devtools.localapi.BrokerOperation
import com.passvault.core.devtools.localapi.BrokerOperationKind
import com.passvault.core.devtools.localapi.BrokerOperationRequest
import com.passvault.core.devtools.localapi.LocalApi
import com.passvault.core.domain.model.VaultSessionState
import java.net.InetSocketAddress
import java.security.PublicKey
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

internal class LocalApiEnrollment(
    val tls: SSLContext,
    val key: PublicKey,
    val vault: String,
    val items: List<String>,
    val operations: List<DesktopOperation> = emptyList(),
    val approveOperation: (BrokerOperationRequest) -> Boolean = { false },
) {
    override fun toString() = "LocalApiEnrollment([REDACTED])"
}

internal class DesktopOperation(
    val kind: BrokerOperationKind,
    val binding: JsonObject,
    val execute: suspend (BrokerOperationRequest, () -> Boolean) -> JsonObject?,
)

internal class LocalApiStatus(
    val session: VaultSessionState.Unlocked,
    val address: InetSocketAddress,
    val vault: String,
    val items: List<String>,
) {
    override fun toString() = "LocalApiStatus([REDACTED])"
}

internal class DesktopDeveloperToolsHost(
    states: Flow<VaultSessionState>,
    scope: CoroutineScope,
    private val auditTrail: () -> AuditTrail = { AuditTrail() },
) : AutoCloseable {
    // Enabling requires a synchronous snapshot of the authoritative repository state.
    private val snapshot = states as? StateFlow<VaultSessionState>
    private var closed = false
    private var epoch = 0L
    private var bound: VaultSessionState.Unlocked? = null
    private var api: LocalApi? = null
    private var listenerAudit: AuditTrail? = null
    private val listenerState = MutableStateFlow<LocalApiStatus?>(null)
    val status = listenerState.asStateFlow()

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
    fun endpoint(): InetSocketAddress? = listenerState.value?.address

    fun enable(
        session: VaultSessionState.Unlocked,
        enrollment: LocalApiEnrollment,
        approve: () -> Boolean,
    ): InetSocketAddress? {
        val expected = synchronized(this) { epoch.takeIf { canEnable(session) } } ?: return null
        return try {
            if (approve()) startApproved(session, enrollment, expected) else null
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    private fun startApproved(
        session: VaultSessionState.Unlocked, enrollment: LocalApiEnrollment, expected: Long,
    ): InetSocketAddress? {
        if (epoch != expected || !canEnable(session)) return null
        val trail = auditTrail()
        val listener = LocalApi(BROKER, enabled = true, audit = trail)
        return try {
            listener.register(CLIENT, enrollment.key, enrollment.vault, enrollment.items)
            registerOperations(listener, session, enrollment)
            val endpoint = listener.start("127.0.0.1", enrollment.tls)
            if (snapshot?.value != session) {
                listener.close()
                null
            } else {
                trail.record(AuditEvent.API_LISTENER_START, true)
                listenerAudit = trail
                bound = session
                api = listener
                listenerState.value = LocalApiStatus(session, endpoint, enrollment.vault, enrollment.items.toList())
                endpoint
            }
        } catch (_: Exception) {
            listener.close()
            null
        }
    }

    private fun registerOperations(
        listener: LocalApi, session: VaultSessionState.Unlocked, enrollment: LocalApiEnrollment,
    ) {
        val current = { isCurrent(session, listener) }
        for (operation in enrollment.operations) {
            listener.registerOperation(BrokerOperation(
                CLIENT, enrollment.vault, operation.kind, operation.binding,
                approve = { request -> current() && enrollment.approveOperation(request) && current() },
                execute = { request ->
                    runBlocking {
                        if (current()) operation.execute(request, current).takeIf { current() } else null
                    }
                },
            ))
        }
    }

    @Synchronized
    private fun isCurrent(session: VaultSessionState.Unlocked, listener: LocalApi): Boolean =
        !closed && api === listener && snapshot?.value == session

    @Synchronized
    private fun canEnable(session: VaultSessionState.Unlocked) =
        !closed && observer.isActive && api == null && snapshot?.value == session

    @Synchronized
    fun revoke(status: LocalApiStatus) {
        if (listenerState.value === status && snapshot?.value == status.session) disable()
    }

    fun isCurrent(session: VaultSessionState.Unlocked): Boolean = snapshot?.value == session

    @Synchronized
    fun disable() {
        epoch++
        val listener = api
        val trail = listenerAudit
        listenerAudit = null
        api = null
        listenerState.value = null
        bound = null
        if (listener != null) {
            try {
                runCatching { listener.revokeClient(CLIENT) }
            } finally {
                listener.lock()
                runCatching { trail?.record(AuditEvent.API_LISTENER_STOP, true) }
            }
        }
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
