package com.passvault.shared.expansion

import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.security.audit.SecurityAuditLog
import com.passvault.core.security.recovery.EmergencyAccessService
import com.passvault.core.security.recovery.GrantState
import com.passvault.core.security.recovery.RecoveryKitGenerator
import com.passvault.core.security.recovery.RecoverySlot
import com.passvault.core.security.rotation.ReauthenticationGate
import com.passvault.core.security.rotation.SensitiveAction
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import okio.Buffer

internal actual fun createExpansionRecovery(context: ExpansionContext): ExpansionRecovery {
    val recovery = RecoveryKitGenerator(context.crypto, context.state("recovery-kit"))
    val gate = ReauthenticationGate(context.coordinator, { _, _ -> context.authentication.confirm() })
    val emergency = EmergencyAccessService.persistent(
        context.crypto, gate, SecurityAuditLog(), context.state("emergency-access"),
    )
    return ExpansionRecovery(
        recovery = RecoveryKitController(JvmRecoveryKit(context, recovery, gate)),
        emergency = EmergencyAccessController(JvmEmergencyAccess(context, emergency, gate)),
        close = gate::close,
    )
}

private class JvmRecoveryKit(
    private val context: ExpansionContext,
    private val generator: RecoveryKitGenerator,
    private val gate: ReauthenticationGate,
) : RecoveryKitAccess {
    override suspend fun activeFingerprint() = generator.activeSlot()?.id?.toString()

    override suspend fun generate(): com.passvault.core.domain.model.SensitiveText {
        val vault = parseJvmVaultUuid(context.vaultId)
        val slot = RecoverySlot(vault, generator.nextEpoch(), UUID.randomUUID())
        check(gate.authenticate(SensitiveAction.RECOVERY_EXPORT, slot.binding()))
        context.requireCurrent()
        check(generator.activeSlot() == null)
        return context.withKey { key -> generator.generate(slot, key) }.use { kit ->
            try {
                kit.exportCode(gate)
            } finally {
                kit.envelope.clear()
            }
        }
    }

    override suspend fun verify(code: CharArray): Boolean {
        val recovered = try {
            generator.recoverActive(code)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return try {
            context.withKey { context.crypto.constantTimeEquals(it, recovered) }
        } finally {
            recovered.fill(0)
        }
    }

    override suspend fun revoke() {
        val target = requireNotNull(generator.activeSlot()).binding()
        check(gate.authenticate(SensitiveAction.RECOVERY_EXPORT, target))
        context.requireCurrent()
        gate.consume(SensitiveAction.RECOVERY_EXPORT, target)
        generator.revokeActive()
    }
}

@OptIn(ExperimentalEncodingApi::class)
private class JvmEmergencyAccess(
    private val context: ExpansionContext,
    private val service: EmergencyAccessService,
    private val gate: ReauthenticationGate,
) : EmergencyAccess {
    override suspend fun contacts() = service.contacts().map { grant ->
        EmergencyContact(grant.id.toString(), grant.fingerprint, grant.delayDays, grant.state.contactStatus,
            grant.deadline.takeIf { grant.state == GrantState.REQUESTED })
    }

    override suspend fun enroll(publicKey: String, waitingDays: Int) {
        val key = EmergencyAccessService.recipientKey(Base64.decode(publicKey.trim()))
        authenticate(SensitiveAction.EMERGENCY_ENROLL, EmergencyAccessService.enrollmentTarget(key, waitingDays))
        service.enroll(key, waitingDays)
    }

    override suspend fun request(id: String) {
        check(context.authentication.confirm())
        context.requireCurrent()
        service.request(UUID.fromString(id))
    }

    override suspend fun release(id: String, approveNow: Boolean): String {
        authenticate(SensitiveAction.EMERGENCY_APPROVE, id)
        if (!approveNow) gate.consume(SensitiveAction.EMERGENCY_APPROVE, id)
        val envelope = context.withKey { key -> service.release(UUID.fromString(id), key, approveNow) }
        return try {
            val public = envelope.ephemeralKey.encoded
            val wrapped = CryptoEnvelope.encode(envelope.wrapped)
            val bytes = Buffer().writeUtf8("PVE1").writeUtf8(id).writeInt(public.size).write(public)
                .write(envelope.wrapped.nonce).write(wrapped).readByteArray()
            Base64.encode(bytes)
        } finally {
            envelope.wrapped.clear()
        }
    }

    override suspend fun deny(id: String) = service.deny(UUID.fromString(id))

    override suspend fun cancel(id: String) = service.cancel(UUID.fromString(id))

    override suspend fun revoke(id: String) {
        authenticate(SensitiveAction.EMERGENCY_REVOKE, id)
        service.revoke(UUID.fromString(id))
    }

    private suspend fun authenticate(action: SensitiveAction, target: String) {
        check(gate.authenticate(action, target))
        context.requireCurrent()
    }
}

private fun parseJvmVaultUuid(vaultId: String): UUID {
    val stripped = vaultId.removePrefix("vault-")
    return runCatching { UUID.fromString(stripped) }.getOrElse {
        val digest = MessageDigest.getInstance("SHA-256").digest(vaultId.encodeToByteArray())
        val buf = Buffer().write(digest, 0, 16)
        UUID(buf.readLong(), buf.readLong())
    }
}

private val GrantState.contactStatus get() = when (this) {
    GrantState.ENROLLED -> EmergencyStatus.Enrolled
    GrantState.REQUESTED -> EmergencyStatus.Requested
    GrantState.RELEASED -> EmergencyStatus.Released
    GrantState.DENIED -> EmergencyStatus.Denied
    GrantState.REVOKED -> EmergencyStatus.Revoked
    GrantState.CANCELLED -> EmergencyStatus.Cancelled
}
