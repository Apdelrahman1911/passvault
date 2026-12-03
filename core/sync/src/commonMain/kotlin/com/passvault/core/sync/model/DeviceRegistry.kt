package com.passvault.core.sync.model

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.sync.crypto.SyncWire
import com.passvault.core.sync.sharing.AgreementKey
import com.passvault.core.sync.sharing.EncryptedShareEnvelope
import com.passvault.core.sync.sharing.ItemSharing
import com.passvault.core.sync.transport.digest
import kotlinx.serialization.Serializable
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

@Serializable
class EnrolledDevice(val id: String, val signingFingerprint: String, val agreementKey: String) : RedactedSyncValue()

@Serializable
class MembershipRevision(
    val vaultId: String, val epoch: Long, val active: Map<String, EnrolledDevice>,
    val revoked: Set<String>, val predecessor: String?,
) : RedactedSyncValue()

@Serializable
class SignedMembership(val revision: MembershipRevision, val signature: ByteArray) : RedactedSyncValue() {
    internal fun payload() = "passvault/membership/v1/".encodeToByteArray() +
        SyncWire.encode(revision)
    val hash get() = payload().digest()
}

class Enrollment(val signed: SignedMembership, val grants: Map<String, EncryptedShareEnvelope>) : RedactedSyncValue()

/** The authority signs with an independently pinned administration key; ordinary device keys cannot issue grants. */
class DeviceRegistry(private val crypto: CryptoEngine, private val authority: DeviceIdentity,
    private val sharing: ItemSharing, private val ownerId: String) {
    fun verify(next: SignedMembership, previous: SignedMembership?) {
        val rev = next.revision
        require(authority.verify(ownerId, next.payload(), next.signature))
        require(rev.active.isNotEmpty() && rev.active.keys.none { it in rev.revoked })
        require(rev.active.all { (id, device) -> id == device.id })
        if (previous == null) {
            require(rev.epoch == 1L && rev.predecessor == null)
        } else {
            require(authority.verify(ownerId, previous.payload(), previous.signature))
            require(rev.vaultId == previous.revision.vaultId && rev.predecessor == previous.hash)
            require(rev.epoch > previous.revision.epoch && rev.epoch - previous.revision.epoch == 1L)
            val removed = previous.revision.active.keys - rev.active.keys
            require(rev.revoked.containsAll(previous.revision.revoked + removed))
        }
    }

    suspend fun enroll(vault: String, previous: SignedMembership?, device: EnrolledDevice): Enrollment {
        val devices = previous?.revision?.active.orEmpty()
        require(device.id !in devices && device.id !in previous?.revision?.revoked.orEmpty())
        return issue(vault, previous, devices + (device.id to device), previous?.revision?.revoked.orEmpty())
    }

    suspend fun revoke(previous: SignedMembership, deviceId: String): Enrollment {
        val rev = previous.revision
        require(deviceId in rev.active)
        return issue(rev.vaultId, previous, rev.active - deviceId, rev.revoked + deviceId)
    }

    suspend fun accept(enrollment: Enrollment, previous: SignedMembership?, deviceId: String,
        recipient: AgreementKey, now: Long): SyncMembership {
        val signed = enrollment.signed
        verify(signed, previous)
        val rev = signed.revision
        val expected = requireNotNull(rev.active.getValue(deviceId).agreementKey.decodeBase64()).toByteArray()
        require(expected.contentEquals(recipient.publicKey))
        val grant = enrollment.grants.getValue(deviceId)
        val fields = sharing.open(grant, recipient, now, { it.sender == ownerId }, { true })
        require(fields["membership"] == signed.hash && fields["device"] == deviceId)
        val root = requireNotNull(fields.getValue("root").decodeBase64()).toByteArray()
        return SyncMembership(rev.vaultId, rev.epoch, root, rev.active.keys, rev.revoked)
    }

    /** Rebuild a keyring from locally trusted epoch roots and their complete signed history. */
    fun authenticateEpochs(history: List<SignedMembership>, roots: Map<Long, ByteArray>): AuthenticatedEpochKeyring {
        require(history.isNotEmpty() && roots.isNotEmpty())
        history.forEachIndexed { index, signed -> verify(signed, history.getOrNull(index - 1)) }
        require(roots.keys.all { epoch -> history.any { it.revision.epoch == epoch } })
        return AuthenticatedEpochKeyring(history, roots)
    }

    /** Open retained-device grants in order. Keep the resulting roots in encrypted local storage. */
    suspend fun acceptEpochs(history: List<Enrollment>, deviceId: String, recipient: AgreementKey, now: Long):
        AuthenticatedEpochKeyring {
        val roots = mutableMapOf<Long, ByteArray>()
        return try {
            history.forEachIndexed { index, enrollment ->
                val previous = history.getOrNull(index - 1)?.signed
                verify(enrollment.signed, previous)
                if (deviceId in enrollment.signed.revision.active) {
                    val accepted = accept(enrollment, previous, deviceId, recipient, now)
                    roots[accepted.epoch] = accepted.epochRoot
                }
            }
            authenticateEpochs(history.map { it.signed }, roots)
        } finally {
            roots.values.forEach(crypto::secureWipe)
        }
    }

    private suspend fun issue(vault: String, previous: SignedMembership?, active: Map<String, EnrolledDevice>,
        revoked: Set<String>): Enrollment {
        require(authority.deviceId == ownerId)
        val epoch = (previous?.revision?.epoch ?: 0L) + 1
        val rev = MembershipRevision(vault, epoch, active, revoked, previous?.hash)
        val signed = SignedMembership(rev, authority.sign(SignedMembership(rev, byteArrayOf()).payload()))
        verify(signed, previous)
        val root = crypto.generateMasterKey().getOrThrow()
        return try {
            val grants = active.mapValues { (id, device) ->
                val fields = mapOf("membership" to signed.hash, "device" to id, "root" to root.toByteString().base64())
                sharing.seal(fields, fields.keys,
                    requireNotNull(device.agreementKey.decodeBase64()).toByteArray(), null)
            }
            Enrollment(signed, grants)
        } finally {
            root.fill(0)
        }
    }
}
