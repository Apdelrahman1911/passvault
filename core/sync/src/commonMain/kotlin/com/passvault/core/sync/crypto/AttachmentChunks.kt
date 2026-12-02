package com.passvault.core.sync.crypto

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.sync.model.RedactedSyncValue
import com.passvault.core.sync.model.SyncDeltaOperation
import com.passvault.core.sync.transport.SyncTransport
import com.passvault.core.sync.transport.digest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.toByteString

/** Persist this plan only inside an authenticated encrypted attachment manifest. */
@Serializable
class AttachmentPlan internal constructor(
    val fileId: String,
    val epoch: Long,
    val vaultId: String,
    val fileKey: ByteArray,
    val length: Int,
    val plaintextDigest: String,
    val chunks: List<String>,
) : RedactedSyncValue() {
    fun encodeForEncryptedRecord(): String = Json.encodeToString(this)
    companion object {
        fun decodeFromEncryptedRecord(value: String): AttachmentPlan = Json.decodeFromString(value)
    }
}

/** Keyed by ciphertext SHA-256. A completed write becomes visible atomically. */
interface AttachmentChunkCache {
    suspend fun get(hash: String): ByteArray?
    suspend fun put(hash: String, bytes: ByteArray)
}

class AttachmentChunks(private val crypto: CryptoEngine) {
    private val keys = SyncKeyHierarchy(crypto)

    /** Staged ciphertext is reusable after interrupted transfers. */
    suspend fun stage(vaultId: String, epoch: Long, bytes: ByteArray,
        stageChunk: suspend (EncryptedSyncObject) -> Unit): AttachmentPlan {
        val fileId = crypto.generateRandom(24).getOrThrow().toByteString().hex()
        val key = crypto.generateMasterKey().getOrThrow()
        val digests = mutableListOf<String>()
        var start = 0
        while (start < bytes.size) {
            val end = start + minOf(SIZE, bytes.size - start)
            val ctx = context(vaultId, epoch, fileId, digests.size, bytes.size)
            val plain = bytes.copyOfRange(start, end)
            val blob = try { keys.encrypt(key, ctx, plain) } finally { plain.fill(0) }
            stageChunk(blob)
            digests.add(blob.sha256)
            start = end
        }
        return AttachmentPlan(fileId, epoch, vaultId, key, bytes.size, bytes.digest(), digests)
    }

    suspend fun upload(plan: AttachmentPlan, transport: SyncTransport, staged: suspend (String) -> ByteArray) {
        for (id in plan.chunks) {
            val existing = transport.getObject(id)
            if (existing == null) {
                val bytes = staged(id)
                require(bytes.digest() == id)
                transport.putObject(id, bytes)
            } else {
                require(existing.digest() == id)
            }
        }
    }

    suspend fun download(plan: AttachmentPlan, transport: SyncTransport, cache: AttachmentChunkCache) =
        download(plan) { hash ->
            val cached = cache.get(hash)
            if (cached != null && cached.digest() == hash) cached else {
                val bytes = requireNotNull(transport.getObject(hash))
                require(bytes.digest() == hash)
                cache.put(hash, bytes)
                bytes
            }
        }

    suspend fun download(plan: AttachmentPlan, fetch: suspend (String) -> ByteArray): ByteArray {
        require(plan.length >= 0 && plan.chunks.size.toLong() == (plan.length.toLong() + SIZE - 1) / SIZE)
        val result = ByteArray(plan.length)
        for ((i, hash) in plan.chunks.withIndex()) {
            val blob = EncryptedSyncObject(fetch(hash), hash)
            val ctx = context(plan.vaultId, plan.epoch, plan.fileId, i, plan.length)
            val plain = keys.decrypt(plan.fileKey, ctx, blob)
            try {
                val offset = i * SIZE
                require(plain.size == minOf(SIZE, result.size - offset))
                plain.copyInto(result, offset)
            } finally {
                plain.fill(0)
            }
        }
        require(result.digest() == plan.plaintextDigest)
        return result
    }

    private fun context(vault: String, epoch: Long, id: String, index: Int, length: Int) =
        ObjectContext(vault, "${id}_${index}_$length", epoch, SyncDeltaOperation.ATTACHMENT_CHUNK)

    companion object { const val SIZE = 1_048_576 }
}
