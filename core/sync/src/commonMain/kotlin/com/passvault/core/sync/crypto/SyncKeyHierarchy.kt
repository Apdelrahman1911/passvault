package com.passvault.core.sync.crypto

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.sync.model.RedactedSyncValue
import com.passvault.core.sync.model.SyncDeltaOperation
import com.passvault.core.sync.transport.digest

class ObjectContext(val vaultId: String, val objectId: String, val epoch: Long,
    val type: SyncDeltaOperation) : RedactedSyncValue() {
    init {
        require(epoch > 0)
        require(vaultId.matches(ID) && objectId.matches(ID))
    }

    internal val binding get() = "passvault/sync/object/v1/$vaultId/$epoch/${type.name}/$objectId"
    private companion object { val ID = Regex("[A-Za-z0-9_-]{1,128}") }
}

class EncryptedSyncObject(val bytes: ByteArray, val sha256: String) : RedactedSyncValue()

class SyncKeyHierarchy(private val crypto: CryptoEngine) {
    /** Local wrapping key for independently generated epoch roots. */
    suspend fun wrappingKey(vek: ByteArray) = crypto.deriveSubkey(vek, "passvault/sync/wrap/v1").getOrThrow()

    suspend fun wrapEpochRoot(vek: ByteArray, vaultId: String, epoch: Long, root: ByteArray): EncryptedSyncObject {
        require(root.size == 32)
        val wrap = wrappingKey(vek)
        return try {
            encrypt(wrap, ObjectContext(vaultId, "epoch-root", epoch, SyncDeltaOperation.UPSERT_FOLDER), root)
        } finally {
            crypto.secureWipe(wrap)
        }
    }

    suspend fun unwrapEpochRoot(vek: ByteArray, vaultId: String, epoch: Long, wrapped: EncryptedSyncObject): ByteArray {
        val wrap = wrappingKey(vek)
        return try {
            decrypt(wrap, ObjectContext(vaultId, "epoch-root", epoch, SyncDeltaOperation.UPSERT_FOLDER), wrapped)
                .also { require(it.size == 32) }
        } finally {
            crypto.secureWipe(wrap)
        }
    }

    suspend fun manifestKey(epochRoot: ByteArray) =
        crypto.deriveSubkey(epochRoot, "passvault/sync/manifest/v1").getOrThrow()

    suspend fun encrypt(epochRoot: ByteArray, context: ObjectContext, plaintext: ByteArray): EncryptedSyncObject {
        val key = crypto.deriveSubkey(epochRoot, context.binding).getOrThrow()
        return try {
            val encrypted = crypto.encrypt(plaintext, key, context.binding.encodeToByteArray()).getOrThrow()
            val wire = encrypted.nonce + encrypted.ciphertext
            encrypted.clear()
            EncryptedSyncObject(wire, wire.digest())
        } finally {
            crypto.secureWipe(key)
        }
    }

    suspend fun decrypt(epochRoot: ByteArray, context: ObjectContext, blob: EncryptedSyncObject): ByteArray {
        val wire = blob.bytes
        require(wire.size > 24 && wire.digest() == blob.sha256)
        val cipher = wire.copyOfRange(24, wire.size)
        require(CryptoEnvelope.isSupportedPayload(cipher))
        val key = crypto.deriveSubkey(epochRoot, context.binding).getOrThrow()
        return try {
            crypto.decrypt(cipher, wire.copyOfRange(0, 24), key, context.binding.encodeToByteArray()).getOrThrow()
        } finally {
            crypto.secureWipe(key)
        }
    }
}
