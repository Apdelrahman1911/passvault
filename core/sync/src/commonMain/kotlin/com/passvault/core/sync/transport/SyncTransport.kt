package com.passvault.core.sync.transport

import com.passvault.core.sync.model.RedactedSyncValue
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.ByteString.Companion.toByteString

internal fun ByteArray.digest() = toByteString().sha256().hex()

class ManifestRead(val bytes: ByteArray, val etag: String) : RedactedSyncValue()

interface SyncTransport {
    suspend fun getManifest(deviceId: String): ManifestRead?
    /** Returns the new provider version, or null if the comparison failed. */
    suspend fun putManifest(deviceId: String, bytes: ByteArray, ifMatchEtag: String?): String?
    suspend fun getObject(id: String): ByteArray?
    suspend fun putObject(id: String, bytes: ByteArray)
    suspend fun listObjects(): List<String>
    suspend fun deleteObject(id: String)
    suspend fun healthCheck(): Boolean
}

class InMemorySyncTransport(private val beforeOperation: () -> Unit = {}) : SyncTransport {
    private val lock = Mutex()
    private val heads = mutableMapOf<String, ManifestRead>()
    private val objects = mutableMapOf<String, ByteArray>()

    override suspend fun getManifest(deviceId: String) = lock.withLock {
        beforeOperation()
        heads[deviceId]?.let { ManifestRead(it.bytes.copyOf(), it.etag) }
    }

    override suspend fun putManifest(deviceId: String, bytes: ByteArray, ifMatchEtag: String?) = lock.withLock {
        beforeOperation()
        if (heads[deviceId]?.etag == ifMatchEtag) {
            val stored = bytes.copyOf()
            val head = ManifestRead(stored, "\"" + stored.digest() + "\"")
            heads[deviceId] = head
            head.etag
        } else {
            null
        }
    }

    override suspend fun putObject(id: String, bytes: ByteArray) = lock.withLock {
        beforeOperation()
        val stored = bytes.copyOf()
        require(stored.digest() == id)
        objects[id] = stored
    }

    override suspend fun getObject(id: String) = lock.withLock { beforeOperation(); objects[id]?.copyOf() }
    override suspend fun listObjects() = lock.withLock { beforeOperation(); objects.keys.sorted() }
    override suspend fun deleteObject(id: String) { lock.withLock { beforeOperation(); objects.remove(id) } }
    override suspend fun healthCheck() = true
}
