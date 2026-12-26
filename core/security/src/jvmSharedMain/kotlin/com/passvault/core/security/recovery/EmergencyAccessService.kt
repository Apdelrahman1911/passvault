package com.passvault.core.security.recovery

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.crypto.SodiumRuntime
import com.passvault.core.crypto.SodiumX25519
import com.passvault.core.security.audit.SecurityAuditLog
import com.passvault.core.security.audit.SecurityEvent
import com.passvault.core.security.rotation.ReauthenticationGate
import com.passvault.core.security.rotation.SensitiveAction
import java.security.MessageDigest
import java.security.KeyFactory
import java.security.PublicKey
import java.security.NoSuchAlgorithmException
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import kotlinx.coroutines.delay
import okio.Buffer
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class EmergencyEnvelope(val ephemeralKey: PublicKey, val wrapped: EncryptedData) {
    override fun toString() = "EmergencyEnvelope([REDACTED])"
}

enum class GrantState { ENROLLED, REQUESTED, DENIED, RELEASED, REVOKED, CANCELLED }

data class EmergencyGrantSummary(
    val id: UUID, val fingerprint: String, val delayDays: Int, val state: GrantState, val deadline: Long,
)

private class Grant(val recipient: PublicKey, val delayDays: Int) {
    var requestedAt = 0L
    var deadline = 0L
    var state = GrantState.ENROLLED
}

/** Owner-side authority per live vault. Caller verifies the contact key and request origin before dispatch. */
class EmergencyAccessService private constructor(
    private val crypto: CryptoEngine,
    private val gate: ReauthenticationGate,
    private val audit: SecurityAuditLog,
    private val monotonicMillis: () -> Long,
    private val persistence: EncryptedRecoveryState?,
) {
    constructor(
        crypto: CryptoEngine,
        gate: ReauthenticationGate,
        audit: SecurityAuditLog,
        monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    ) : this(crypto, gate, audit, monotonicMillis, null)

    private val grants = mutableMapOf<UUID, Grant>()
    private val mutex = Mutex()
    private var loaded = false

    private suspend fun load() {
        if (loaded) return
        val bytes = persistence?.read()
        try {
            if (bytes != null) {
                val input = Buffer().write(bytes)
                val count = input.readInt()
                require(count in 0..MAX_GRANTS)
                val restored = buildMap {
                    repeat(count) {
                        val id = UUID(input.readLong(), input.readLong())
                        val days = input.readInt()
                        val keySize = input.readInt()
                        require(days in 1..30 && keySize in 1..128)
                        val key = recipientKey(input.readByteArray(keySize.toLong()))
                        val grant = Grant(key, days)
                        grant.requestedAt = input.readLong()
                        grant.deadline = input.readLong()
                        grant.state = GrantState.valueOf(input.readUtf8LineStrict(16))
                        require(put(id, grant) == null)
                    }
                }
                require(input.exhausted())
                grants.putAll(restored)
            }
            loaded = true
        } finally {
            bytes?.fill(0)
        }
    }

    private suspend fun save() {
        var saved = false
        try {
            persistence?.update {
                val data = Buffer().writeInt(grants.size)
                for ((id, grant) in grants) {
                    val key = grant.recipient.encoded
                    require(key.size in 1..128)
                    data.writeLong(id.mostSignificantBits).writeLong(id.leastSignificantBits)
                        .writeInt(grant.delayDays).writeInt(key.size).write(key)
                        .writeLong(grant.requestedAt).writeLong(grant.deadline)
                        .writeUtf8(grant.state.name).writeByte(10)
                }
                data.readByteArray() to Unit
            }
            saved = true
        } finally {
            if (!saved) {
                grants.clear()
                loaded = false
            }
        }
    }


    suspend fun enroll(recipient: PublicKey, days: Int): UUID = mutex.withLock {
        load()
        require(days in 1..30 && grants.size < MAX_GRANTS)
        require(recipient.algorithm in setOf("X25519", "XDH"))
        rawPublicKey(recipient.encoded)
        gate.consume(SensitiveAction.EMERGENCY_ENROLL, enrollmentTarget(recipient, days))
        val id = UUID.randomUUID()
        grants[id] = Grant(recipient, days)
        save()
        record(SecurityEvent.EMERGENCY_ENROLL, id)
        id
    }

    suspend fun state(id: UUID): GrantState = mutex.withLock {
        load()
        grants.getValue(id).state
    }

    suspend fun contacts(): List<EmergencyGrantSummary> = mutex.withLock {
        load()
        grants.map { (id, grant) ->
            EmergencyGrantSummary(id, fingerprint(grant.recipient), grant.delayDays, grant.state, grant.deadline)
        }
    }

    suspend fun cancel(id: UUID) = mutex.withLock {
        load()
        val grant = grants.getValue(id)
        check(grant.state == GrantState.REQUESTED)
        grant.state = GrantState.CANCELLED
        save()
        record(SecurityEvent.EMERGENCY_DENY, id)
    }

    suspend fun request(id: UUID) = mutex.withLock {
        load()
        val grant = grants.getValue(id)
        check(grant.state == GrantState.ENROLLED)
        grant.requestedAt = monotonicMillis()
        grant.deadline = Math.addExact(grant.requestedAt, grant.delayDays * 86_400_000L)
        grant.state = GrantState.REQUESTED
        save()
        record(SecurityEvent.EMERGENCY_REQUEST, id)
    }

    suspend fun revoke(id: UUID) = mutex.withLock {
        load()
        val grant = grants.getValue(id)
        check(grant.state == GrantState.ENROLLED || grant.state == GrantState.REQUESTED)
        gate.consume(SensitiveAction.EMERGENCY_REVOKE, id.toString())
        grant.state = GrantState.REVOKED
        save()
        record(SecurityEvent.REVOKE, id)
    }

    suspend fun deny(id: UUID) = mutex.withLock {
        load()
        val grant = grants.getValue(id)
        check(grant.state == GrantState.REQUESTED)
        grant.state = GrantState.DENIED
        save()
        record(SecurityEvent.EMERGENCY_DENY, id)
    }

    suspend fun release(id: UUID, vek: ByteArray, approveNow: Boolean = false): EmergencyEnvelope = mutex.withLock {
        require(vek.size == 32)
        load()
        val grant = grants.getValue(id)
        check(grant.state == GrantState.REQUESTED)
        if (approveNow) {
            gate.consume(SensitiveAction.EMERGENCY_APPROVE, id.toString())
        } else {
            check(monotonicMillis() >= grant.deadline)
        }
        SodiumRuntime.ensureInitialized()
        val secret = crypto.generateRandom(32).getOrThrow()
        val (ephemeral, shared) = try {
            val key = recipientKey(X25519_SPKI + SodiumX25519.publicKey(secret))
            key to SodiumX25519.agree(secret, rawPublicKey(grant.recipient.encoded))
        } finally {
            secret.fill(0)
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
        var transferred = false
        try {
            grant.state = GrantState.RELEASED
            save()
            if (approveNow) record(SecurityEvent.EMERGENCY_APPROVE, id)
            record(SecurityEvent.EMERGENCY_RELEASE, id)
            EmergencyEnvelope(ephemeral, wrapped).also { transferred = true }
        } finally {
            if (!transferred) wrapped.clear()
        }
    }

    /** Wait without holding a VEK. The session owner cancels the job on lock. */
    suspend fun awaitAutomaticRelease(id: UUID, leaseVek: suspend () -> ByteArray): EmergencyEnvelope {
        val wait = mutex.withLock {
            load()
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
        load()
        val now = monotonicMillis()
        grants.filterValues { it.state == GrantState.REQUESTED && now >= it.deadline }.keys.toList()
    }

    companion object {
        private const val MAX_GRANTS = 4096

        /** The injected clock must provide trusted epoch milliseconds across restarts. */
        fun persistent(
            crypto: CryptoEngine,
            gate: ReauthenticationGate,
            audit: SecurityAuditLog,
            state: EncryptedRecoveryState,
            epochMillis: () -> Long = System::currentTimeMillis,
        ): EmergencyAccessService = EmergencyAccessService(crypto, gate, audit, epochMillis, state)

        fun enrollmentTarget(key: PublicKey, days: Int): String = "${fingerprint(key)}:$days"

        fun recipientKey(encoded: ByteArray): PublicKey {
            val spki = when (encoded.size) {
                32 -> X25519_SPKI + encoded
                else -> {
                    rawPublicKey(encoded)
                    encoded
                }
            }
            return try {
                KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(spki))
            } catch (_: NoSuchAlgorithmException) {
                RawX25519Key(spki.copyOf())
            }
        }

        private fun rawPublicKey(encoded: ByteArray): ByteArray {
            require(encoded.size == X25519_SPKI.size + 32)
            require(encoded.copyOfRange(0, X25519_SPKI.size).contentEquals(X25519_SPKI))
            return encoded.copyOfRange(X25519_SPKI.size, encoded.size)
        }

        private fun fingerprint(key: PublicKey) =
            MessageDigest.getInstance("SHA-256").digest(key.encoded).toHexString()

        private val X25519_SPKI = "302a300506032b656e032100".hexToByteArray()
    }

    private fun record(event: SecurityEvent, id: UUID) = audit.append(event, System.currentTimeMillis(), id)
}

private class RawX25519Key(private val bytes: ByteArray) : PublicKey {
    override fun getAlgorithm() = "X25519"
    override fun getFormat() = "X.509"
    override fun getEncoded() = bytes.copyOf()
}
