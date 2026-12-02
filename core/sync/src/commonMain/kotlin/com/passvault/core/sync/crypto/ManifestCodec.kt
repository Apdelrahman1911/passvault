package com.passvault.core.sync.crypto

import com.passvault.core.sync.model.DeviceIdentity
import com.passvault.core.sync.model.RedactedSyncValue
import com.passvault.core.sync.model.SyncDeltaOperation
import com.passvault.core.sync.model.SyncMembership
import com.passvault.core.sync.model.SyncVaultManifest
import com.passvault.core.sync.transport.digest
import kotlinx.serialization.Serializable
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

@Serializable
private class SignedHead(val author: String, val body: String, val signature: String) : RedactedSyncValue()

internal class ManifestCodec(
    private val membership: SyncMembership,
    private val identity: DeviceIdentity,
    private val keys: SyncKeyHierarchy,
) {
    private val context = ObjectContext(membership.vaultId, "manifest", membership.epoch,
        SyncDeltaOperation.UPSERT_FOLDER)

    suspend fun encode(manifest: SyncVaultManifest): ByteArray {
        val key = keys.manifestKey(membership.epochRoot)
        val encoded = try {
            keys.encrypt(key, context, SyncWire.encode(manifest))
        } finally {
            key.fill(0)
        }
        val signed = SignedHead(identity.deviceId, encoded.bytes.toByteString().base64(),
            identity.sign(signatureInput(encoded.bytes)).toByteString().base64())
        return SyncWire.encode(signed)
    }

    private fun signatureInput(bytes: ByteArray) =
        "passvault/manifest/sign/v1/${membership.vaultId}/${membership.epoch}/${bytes.digest()}".encodeToByteArray()

    suspend fun decode(wire: ByteArray): SyncVaultManifest {
        val signed = SyncWire.decode<SignedHead>(wire)
        require(signed.author in membership.active)
        val bytes = requireNotNull(signed.body.decodeBase64()).toByteArray()
        val signature = requireNotNull(signed.signature.decodeBase64()).toByteArray()
        require(identity.verify(signed.author, signatureInput(bytes), signature))
        val key = keys.manifestKey(membership.epochRoot)
        val manifest = try {
            val plain = keys.decrypt(key, context, EncryptedSyncObject(bytes, bytes.digest()))
            try { SyncWire.decode<SyncVaultManifest>(plain) } finally { plain.fill(0) }
        } finally {
            key.fill(0)
        }
        require(manifest.version == 1 && manifest.author == signed.author && manifest.epoch == membership.epoch)
        require(manifest.manifestRevision > 0 && manifest.activeDevices == membership.active)
        require(manifest.revokedDevices == membership.revoked
            && manifest.objects.keys.none { it in manifest.tombstones })
        require(manifest.vector.keys.all { it in membership.active } && manifest.vector.values.all { it > 0 })
        require(manifest.compactionFloor in 0 until manifest.manifestRevision)
        require(manifest.tombstones.values.all { it.revision in 1..manifest.manifestRevision && it.deletedAt >= 0 })
        return manifest
    }
}
