package com.passvault.core.security.recovery

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.security.audit.SecurityAuditLog
import com.passvault.core.security.audit.SecurityEvent
import com.passvault.core.security.rotation.ReauthenticationGate
import com.passvault.core.security.rotation.SensitiveAction
import java.security.MessageDigest
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.util.UUID
import javax.crypto.KeyAgreement
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class EmergencyEnvelope(val ephemeralKey: PublicKey, val wrapped: EncryptedData) {
    override fun toString() = "EmergencyEnvelope([REDACTED])"
}

enum class GrantState { ENROLLED, REQUESTED, DENIED, RELEASED, REVOKED }

private class Grant(val recipient: PublicKey, val delayDays: Int) {
    var deadline = 0L
    var state = GrantState.ENROLLED
}

/** Owner-side authority per live vault. Caller verifies the contact key and request origin before dispatch. */
class EmergencyAccessService(
    private val crypto: CryptoEngine,
    private val gate: ReauthenticationGate,
    private val audit: SecurityAuditLog,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val grants = mutableMapOf<UUID, Grant>()
    private val mutex = Mutex()

    suspend fun enroll(recipient: PublicKey, days: Int): UUID = mutex.withLock {
        require(days in 1..30)
        require(recipient.algorithm in setOf("X25519", "XDH"))
        gate.consume(SensitiveAction.EMERGENCY_ENROLL, enrollmentTarget(recipient, days))
        val id = UUID.randomUUID()
        grants[id] = Grant(recipient, days)
        record(SecurityEvent.EMERGENCY_ENROLL, id)
        id
    }

    suspend fun state(id: UUID): GrantState = mutex.withLock { grants.getValue(id).state }

    suspend fun request(id: UUID) = mutex.withLock {
        val grant = grants.getValue(id)
        check(grant.state == GrantState.ENROLLED)
        grant.deadline = Math.addExact(monotonicMillis(), grant.delayDays * 86_400_000L)
        grant.state = GrantState.REQUESTED
        record(SecurityEvent.EMERGENCY_REQUEST, id)
    }

    suspend fun revoke(id: UUID) = mutex.withLock {
        val grant = grants.getValue(id)
        check(grant.state == GrantState.ENROLLED || grant.state == GrantState.REQUESTED)
        gate.consume(SensitiveAction.EMERGENCY_REVOKE, id.toString())
        grant.state = GrantState.REVOKED
        record(SecurityEvent.REVOKE, id)
    }

    suspend fun deny(id: UUID) = mutex.withLock {
        val grant = grants.getValue(id)
        check(grant.state == GrantState.REQUESTED)
        grant.state = GrantState.DENIED
        record(SecurityEvent.EMERGENCY_DENY, id)
    }

    suspend fun release(id: UUID, vek: ByteArray, approveNow: Boolean = false): EmergencyEnvelope = mutex.withLock {
        require(vek.size == 32)
        val grant = grants.getValue(id)
        check(grant.state == GrantState.REQUESTED)
        if (approveNow) {
            gate.consume(SensitiveAction.EMERGENCY_APPROVE, id.toString())
        } else {
            check(monotonicMillis() >= grant.deadline)
        }
        val ephemeral = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        val shared = KeyAgreement.getInstance("X25519").run {
            init(ephemeral.private)
            doPhase(grant.recipient, true)
            generateSecret()
        }
        val context = "PV-EMERGENCY-1:$id"
        val kek = try {
            crypto.deriveSubkey(shared, context).getOrThrow()
        } finally {
            shared.fill(0)
        }
        val wrapped = try {
            crypto.encrypt(vek, kek, context.encodeToByteArray()).getOrThrow()
        } finally {
            kek.fill(0)
        }
        if (approveNow) record(SecurityEvent.EMERGENCY_APPROVE, id)
        grant.state = GrantState.RELEASED
        record(SecurityEvent.EMERGENCY_RELEASE, id)
        EmergencyEnvelope(ephemeral.public, wrapped)
    }

    /** Wait without holding a VEK. The session owner cancels the job on lock. */
    suspend fun awaitAutomaticRelease(id: UUID, leaseVek: suspend () -> ByteArray): EmergencyEnvelope {
        val wait = mutex.withLock {
            val grant = grants.getValue(id)
            check(grant.state == GrantState.REQUESTED)
            (grant.deadline - monotonicMillis()).coerceAtLeast(0L)
        }
        delay(wait)
        check(state(id) == GrantState.REQUESTED)
        val vek = leaseVek()
        return try {
            release(id, vek)
        } finally {
            vek.fill(0)
        }
    }

    /** Foreground owner scheduler calls this when the vault is available. */
    suspend fun dueRequests(): List<UUID> = mutex.withLock {
        val now = monotonicMillis()
        grants.filterValues { it.state == GrantState.REQUESTED && now >= it.deadline }.keys.toList()
    }

    companion object {
        fun enrollmentTarget(key: PublicKey, days: Int): String {
            val fingerprint = MessageDigest.getInstance("SHA-256").digest(key.encoded).toHexString()
            return "$fingerprint:$days"
        }
    }

    private fun record(event: SecurityEvent, id: UUID) = audit.append(event, System.currentTimeMillis(), id)
}
