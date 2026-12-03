package com.passvault.core.security.rotation

import com.passvault.core.security.EntrySensitiveStateOwner
import com.passvault.core.security.VaultUiSecurityCoordinator

enum class SensitiveAction {
    PLAINTEXT_EXPORT, RECOVERY_EXPORT, ROTATE, EMERGENCY_ENROLL, EMERGENCY_APPROVE, HARDWARE_CHANGE, EMERGENCY_REVOKE,
}

/** Per-session broker. The composition root supplies a trusted fresh-authentication ceremony. */
class ReauthenticationGate(
    coordinator: VaultUiSecurityCoordinator,
    private val verify: suspend (SensitiveAction, String) -> Boolean,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) : EntrySensitiveStateOwner, AutoCloseable {
    private var lease: SensitiveAction? = null
    private var target = ""
    private var issued = 0L
    private var challenge: Any? = null
    private var closed = false
    private val registration = coordinator.registerEntrySensitiveState(this)

    suspend fun authenticate(action: SensitiveAction, targetId: String): Boolean {
        val pending = synchronized(this) {
            check(!closed)
            onLock()
            Any().also { challenge = it }
        }
        val verified = verify(action, targetId)
        return synchronized(this) {
            val valid = verified && challenge === pending
            if (valid) {
                lease = action
                target = targetId
                issued = monotonicMillis()
                challenge = null
            }
            valid
        }
    }

    @Synchronized
    fun consume(action: SensitiveAction, targetId: String) {
        val allowed = lease == action && target == targetId && monotonicMillis() - issued in 0L until 60_000L
        onLock()
        check(allowed) { "Fresh authentication required" }
    }

    override fun clearForLock() = onLock()

    @Synchronized
    fun onLock() {
        lease = null
        target = ""
        challenge = null
    }

    @Synchronized
    override fun close() {
        closed = true
        onLock()
        registration.close()
    }
}
