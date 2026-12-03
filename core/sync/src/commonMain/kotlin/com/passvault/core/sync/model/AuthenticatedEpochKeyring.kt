package com.passvault.core.sync.model

import com.passvault.core.sync.crypto.ManifestCodec
import com.passvault.core.sync.crypto.SyncKeyHierarchy

/** Historical decryption keys are usable only with the membership signed for their own epoch. */
class AuthenticatedEpochKeyring internal constructor(history: List<SignedMembership>, roots: Map<Long, ByteArray>) :
    RedactedSyncValue() {
    private val fingerprints = history.associate { signed ->
        signed.revision.epoch to signed.revision.active.mapValues { it.value.signingFingerprint }
    }
    private val memberships = history.mapNotNull { signed ->
        val rev = signed.revision
        roots[rev.epoch]?.let { root ->
            rev.epoch to SyncMembership(
                rev.vaultId, rev.epoch, root.copyOf(), rev.active.keys.toSet(), rev.revoked.toSet(),
            )
        }
    }.toMap()
    private val latest = history.last().revision.epoch

    fun current(): SyncMembership {
        val member = memberships.getValue(latest)
        return SyncMembership(member.vaultId, member.epoch, member.epochRoot.copyOf(), member.active, member.revoked)
    }

    /** The caller owns these key copies and should persist them only in the encrypted state store. */
    fun copyEpochRoots(): Map<Long, ByteArray> = memberships.mapValues { (_, member) -> member.epochRoot.copyOf() }

    fun clear() = memberships.values.forEach { it.epochRoot.fill(0) }

    internal fun requireCurrent(member: SyncMembership) {
        val current = memberships.getValue(latest)
        require(member.vaultId == current.vaultId && member.epoch == latest)
        require(member.active == current.active && member.revoked == current.revoked)
        require(member.epochRoot.contentEquals(current.epochRoot))
    }

    internal fun codec(member: SyncMembership, identity: DeviceIdentity, keys: SyncKeyHierarchy) =
        ManifestCodec(member, identity, keys, fingerprints.getValue(member.epoch))

    internal fun codec(epoch: Long, identity: DeviceIdentity, keys: SyncKeyHierarchy) =
        codec(memberships.getValue(epoch), identity, keys)

    internal fun mayRotate(parentEpoch: Long, author: String) = author in fingerprints.getValue(parentEpoch)
}
