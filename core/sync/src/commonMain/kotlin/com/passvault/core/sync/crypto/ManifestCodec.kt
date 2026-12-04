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
    private val fingerprints: Map<String, String>? = null,
) {
    private val context = ObjectContext(membership.vaultId, "manifest", membership.epoch,
        SyncDeltaOperation.UPSERT_FOLDER)

    suspend fun encode(manifest: SyncVaultManifest): ByteArray {
        require(manifest.author == identity.deviceId)
        val body = SyncWire.encode(manifest)
        val signed = try {
            SignedHead(identity.deviceId, body.toByteString().base64(),
                identity.sign(signatureInput(body, 2)).toByteString().base64())
        } finally {
            body.fill(0)
        }
        val plain = SyncWire.encode(signed)
        val key = keys.manifestKey(membership.epochRoot)
        return try {
            V2 + keys.encrypt(key, context, plain).bytes
        } finally {
            plain.fill(0)
            key.fill(0)
        }
    }

    private fun signatureInput(bytes: ByteArray, version: Int) =
        ("passvault/manifest/sign/v$version/${membership.vaultId}/" +
            "${membership.epoch}/${bytes.digest()}").encodeToByteArray()

    private suspend fun decrypt(bytes: ByteArray): ByteArray {
        val key = keys.manifestKey(membership.epochRoot)
        return try {
            keys.decrypt(key, context, EncryptedSyncObject(bytes, bytes.digest()))
        } finally {
            key.fill(0)
        }
    }

    suspend fun decode(wire: ByteArray): SyncVaultManifest {
        val encryptedSigner = wire.size > V2.size && V2.indices.all { wire[it] == V2[it] }
        val signed = if (encryptedSigner) {
            val plain = decrypt(wire.copyOfRange(V2.size, wire.size))
            try { SyncWire.decode<SignedHead>(plain) } finally { plain.fill(0) }
        } else {
            SyncWire.decode<SignedHead>(wire)
        }
        require(signed.author in membership.active)
        if (fingerprints != null) {
            require(fingerprints.getValue(signed.author) == identity.fingerprint(signed.author))
        }
        val bytes = requireNotNull(signed.body.decodeBase64()).toByteArray()
        val manifest = try {
            val signature = requireNotNull(signed.signature.decodeBase64()).toByteArray()
            require(identity.verify(signed.author, signatureInput(bytes, if (encryptedSigner) 2 else 1), signature))
            if (encryptedSigner) SyncWire.decode<SyncVaultManifest>(bytes) else {
                val plain = decrypt(bytes)
                try { SyncWire.decode<SyncVaultManifest>(plain) } finally { plain.fill(0) }
            }
        } finally {
            bytes.fill(0)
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

    private companion object { val V2 = "PVSH2".encodeToByteArray() }
}
