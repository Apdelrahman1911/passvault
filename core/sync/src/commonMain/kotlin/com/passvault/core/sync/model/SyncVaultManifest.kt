package com.passvault.core.sync.model

import kotlinx.serialization.Serializable

enum class SyncDeltaOperation { UPSERT_ITEM, DELETE_TOMBSTONE, UPSERT_FOLDER, ATTACHMENT_CHUNK }

@Serializable
class SyncObjectRef(val objectId: String, val sha256: String, val type: SyncDeltaOperation) : RedactedSyncValue()

@Serializable
class SyncTombstone(val revision: Long, val deletedAt: Long) : RedactedSyncValue()

@Serializable
class SyncVaultManifest(
    val version: Int = 1,
    val epoch: Long,
    val manifestRevision: Long,
    val author: String,
    val vector: Map<String, Long>,
    val activeDevices: Set<String>,
    val revokedDevices: Set<String>,
    val objects: Map<String, SyncObjectRef>,
    val tombstones: Map<String, SyncTombstone>,
    val previousHash: String?,
    val compactionFloor: Long = 0,
) : RedactedSyncValue()

interface DeviceIdentity {
    val deviceId: String
    fun fingerprint(deviceId: String): String?
    fun sign(bytes: ByteArray): ByteArray
    /** Resolve deviceId against the independently enrolled and pinned device key. */
    fun verify(deviceId: String, bytes: ByteArray, signature: ByteArray): Boolean
}

class SyncMembership(
    val vaultId: String,
    val epoch: Long,
    val epochRoot: ByteArray,
    val active: Set<String>,
    val revoked: Set<String>,
) : RedactedSyncValue() {
    init {
        require(epoch > 0 && epochRoot.size == 32)
        require(active.isNotEmpty() && active.intersect(revoked).isEmpty())
    }
}
