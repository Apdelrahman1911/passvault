package com.passvault.core.sync

import com.passvault.core.sync.crypto.EncryptedSyncObject
import com.passvault.core.sync.crypto.ManifestCodec
import com.passvault.core.sync.crypto.ObjectContext
import com.passvault.core.sync.crypto.SyncKeyHierarchy
import com.passvault.core.sync.crypto.SyncWire
import com.passvault.core.sync.model.AuthenticatedEpochKeyring
import com.passvault.core.sync.model.DeviceIdentity
import com.passvault.core.sync.model.Fields
import com.passvault.core.sync.model.Merged
import com.passvault.core.sync.model.RedactedSyncValue
import com.passvault.core.sync.model.SyncConflict
import com.passvault.core.sync.model.SyncDeltaOperation
import com.passvault.core.sync.model.SyncMembership
import com.passvault.core.sync.model.SyncObjectRef
import com.passvault.core.sync.model.SyncTombstone
import com.passvault.core.sync.model.SyncVaultManifest
import com.passvault.core.sync.model.mergeFields
import com.passvault.core.sync.transport.SyncTransport
import com.passvault.core.sync.transport.digest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SyncCheckpoint(val revision: Long, val epoch: Long, val headHash: String, base: Map<String, Fields>,
    val addresses: Map<String, String> = emptyMap()) : RedactedSyncValue() {
    val base = base.mapValues { it.value.toMap() }
}

class SyncResult(
    val checkpoint: SyncCheckpoint?,
    val items: Map<String, Fields>,
    val conflicts: Map<String, SyncConflict>,
    val kinds: Map<String, SyncDeltaOperation> = emptyMap(),
) : RedactedSyncValue()

/** Atomically commit successful results. Resolve every conflict before committing a conflicting result. */
class SyncEngine(
    private val membership: SyncMembership,
    private val identity: DeviceIdentity,
    private val keys: SyncKeyHierarchy,
    private val transport: SyncTransport,
    private val epochKeyring: AuthenticatedEpochKeyring? = null,
) {
    private val codec = epochKeyring?.codec(membership, identity, keys) ?: ManifestCodec(membership, identity, keys)

    init {
        epochKeyring?.requireCurrent(membership)
    }
    private val mutex = Mutex()

    suspend fun sync(checkpoint: SyncCheckpoint?, local: Map<String, Fields>, now: Long,
        restore: Set<String> = emptySet(), kinds: Map<String, SyncDeltaOperation> = emptyMap()): SyncResult =
            mutex.withLock {
        require(now >= 0 && identity.deviceId in membership.active)
        repeat(5) {
            val head = transport.getManifest(HEAD)
            val remote = head?.let { codec.decode(it.bytes) }
            if (remote != null && remote.compactionFloor > 0) {
                require(checkpoint != null || local.isEmpty()) { "Rebootstrap before merging local changes" }
                require(checkpoint == null || checkpoint.revision >= remote.compactionFloor)
            }
            verifyCheckpoint(checkpoint, remote, head?.bytes?.digest())
            val records = readRecords(remote, checkpoint)
            val merged = merge(checkpoint, local, records, remote, restore)

            if (remote != null && (merged.conflicts.isNotEmpty() || merged.items == records)) {
                val pin = SyncCheckpoint(remote.manifestRevision, remote.epoch,
                    requireNotNull(head).bytes.digest(), records, remote.addresses())
                val resolvedKinds = remote.objects.mapValues { it.value.type } + kinds
                return@withLock SyncResult(pin, merged.items, merged.conflicts, resolvedKinds)
            }
            val next = update(remote, merged.items, records, now, head?.bytes?.digest(), kinds)
            val bytes = codec.encode(next)
            transport.putObject(bytes.digest(), bytes)
            if (transport.putManifest(HEAD, bytes, head?.etag) != null) {
                val pin = SyncCheckpoint(next.manifestRevision, next.epoch, bytes.digest(), merged.items,
                    next.addresses())
                val resolvedKinds = next.objects.mapValues { it.value.type } + kinds
                return@withLock SyncResult(pin, merged.items, emptyMap(), resolvedKinds)
            }
        }
        error("Manifest changed during all CAS attempts")
    }

    /** Publish a complete snapshot under an independently provisioned successor epoch. */
    suspend fun rotate(successor: SyncMembership, checkpoint: SyncCheckpoint): SyncCheckpoint = mutex.withLock {
        require(successor.vaultId == membership.vaultId && successor.epoch > membership.epoch)
        require(successor.revoked.containsAll(membership.revoked + (membership.active - successor.active)))
        require(identity.deviceId in membership.active && identity.deviceId in successor.active)
        require(!successor.epochRoot.contentEquals(membership.epochRoot))
        val head = requireNotNull(transport.getManifest(HEAD))
        val old = codec.decode(head.bytes)
        verifyCheckpoint(checkpoint, old, head.bytes.digest())
        require(old.manifestRevision < Long.MAX_VALUE)
        val records = readRecords(old, checkpoint)
        val fresh = SyncEngine(successor, identity, keys, transport)
        val snapshot = fresh.update(null, records, emptyMap(), 0, head.bytes.digest(),
            old.objects.mapValues { it.value.type })
        val revision = old.manifestRevision + 1
        val manifest = SyncVaultManifest(epoch = successor.epoch, manifestRevision = revision, author =
            identity.deviceId,
            vector = snapshot.vector, activeDevices = successor.active, revokedDevices = successor.revoked,
            objects = snapshot.objects, compactionFloor = old.compactionFloor, tombstones = old.tombstones,
                previousHash = head.bytes.digest())
        val bytes = fresh.codec.encode(manifest)
        transport.putObject(bytes.digest(), bytes)
        check(transport.putManifest(HEAD, bytes, head.etag) != null) { "Membership rotation lost CAS" }
        SyncCheckpoint(revision, successor.epoch, bytes.digest(), records, manifest.addresses())
    }

    fun acknowledge(pin: SyncCheckpoint): ByteArray = identity.sign(ackPayload(pin))

    suspend fun compact(pin: SyncCheckpoint, approvals: Map<String, ByteArray>, now: Long,
        retentionMillis: Long): SyncCheckpoint = mutex.withLock {
        require(identity.deviceId in membership.active && now >= 0 && retentionMillis >= 0)
        require(membership.active.all { identity.verify(it, ackPayload(pin), approvals.getValue(it)) })
        val head = requireNotNull(transport.getManifest(HEAD))
        require(head.bytes.digest() == pin.headHash)
        val old = codec.decode(head.bytes)
        require(old.manifestRevision == pin.revision && pin.revision < Long.MAX_VALUE)
        val retained = old.tombstones.filterValues { it.deletedAt > now - retentionMillis }
        if (retained.size == old.tombstones.size) return@withLock pin
        val next = SyncVaultManifest(epoch = old.epoch, manifestRevision = old.manifestRevision + 1,
            author = identity.deviceId, vector = old.vector, activeDevices = old.activeDevices,
            revokedDevices = old.revokedDevices, objects = old.objects, tombstones = retained,
            compactionFloor = pin.revision, previousHash = pin.headHash)
        val bytes = codec.encode(next)
        transport.putObject(bytes.digest(), bytes)
        check(transport.putManifest(HEAD, bytes, head.etag) != null)
        SyncCheckpoint(next.manifestRevision, next.epoch, bytes.digest(), pin.base, next.addresses())
    }

    private fun ackPayload(pin: SyncCheckpoint) =
        ("passvault/snapshot/ack/v1/${membership.vaultId}/" +
            "${pin.epoch}/${pin.revision}/${pin.headHash}").encodeToByteArray()

    private suspend fun verifyCheckpoint(pin: SyncCheckpoint?, remote: SyncVaultManifest?, hash: String?) {
        if (pin != null) {
            require(remote != null && remote.epoch >= pin.epoch && remote.manifestRevision >= pin.revision)
            if (remote.manifestRevision == pin.revision) require(pin.headHash == hash && remote.epoch == pin.epoch)
            var parent: SyncVaultManifest = remote
            var remaining = remote.manifestRevision - pin.revision
            while (remaining > 1) {
                val previous = requireNotNull(parent.previousHash)
                val bytes = requireNotNull(transport.getObject(previous))
                require(bytes.digest() == previous)
                val ancestor = decodeAncestor(bytes, parent, pin.epoch)
                require(ancestor.manifestRevision == parent.manifestRevision - 1)
                parent = ancestor
                remaining--
            }
            if (remaining == 1L) {
                require(parent.previousHash == pin.headHash)
                verifyEpochEdge(parent, pin.epoch)
            }
        }
    }

    private suspend fun decodeAncestor(bytes: ByteArray, child: SyncVaultManifest, floor: Long): SyncVaultManifest {
        val current = if (child.epoch == membership.epoch) codec else historicalCodec(child.epoch)
        val ancestor = try {
            current.decode(bytes)
        } catch (failure: IllegalArgumentException) {
            if (child.epoch <= floor || epochKeyring == null) throw failure
            historicalCodec(child.epoch - 1).decode(bytes)
        }
        verifyEpochEdge(child, ancestor.epoch)
        return ancestor
    }

    private fun historicalCodec(epoch: Long): ManifestCodec =
        requireNotNull(epochKeyring).codec(epoch, identity, keys)

    private fun verifyEpochEdge(child: SyncVaultManifest, parentEpoch: Long) {
        if (child.epoch == parentEpoch) return
        if (epochKeyring == null) {
            // Compatibility for an already pinned direct rotation.
            require(child.epoch > parentEpoch)
        } else {
            require(child.epoch - parentEpoch == 1L)
            require(epochKeyring.mayRotate(parentEpoch, child.author))
        }
    }

    private fun SyncVaultManifest.addresses() = objects.mapValues { it.value.sha256 }

    private suspend fun readRecords(manifest: SyncVaultManifest?, checkpoint: SyncCheckpoint?) =
        manifest?.objects.orEmpty().mapValues { (id, ref) ->
        require(ref.objectId == id && ref.type in RECORD_TYPES)
        if (checkpoint?.addresses?.get(id) == ref.sha256) return@mapValues checkpoint.base.getValue(id)
        val bytes = requireNotNull(transport.getObject(ref.sha256))
        val ctx = ObjectContext(membership.vaultId, ref.objectId, membership.epoch, ref.type)
        val plain = keys.decrypt(membership.epochRoot, ctx, EncryptedSyncObject(bytes, ref.sha256))
        try { SyncWire.decode<Fields>(plain) } finally { plain.fill(0) }
    }

    private fun merge(pin: SyncCheckpoint?, local: Map<String, Fields>, remote: Map<String, Fields>,
        manifest: SyncVaultManifest?, restore: Set<String>): SyncResult {
        val base = pin?.base.orEmpty()
        val items = mutableMapOf<String, Fields>()
        val conflicts = mutableMapOf<String, SyncConflict>()
        for (id in base.keys + local.keys + remote.keys) {
            val tombstone = manifest?.tombstones?.get(id)
            val observedDeletion = pin != null && tombstone != null && pin.revision >= tombstone.revision
            val restored = id in restore && observedDeletion
            val recreated = local[id] != null && base[id] == null
            val result = if (tombstone != null && recreated && !restored) {
                SyncConflict(null, local[id], null, emptySet())
            } else {
                mergeFields(base[id], local[id], remote[id])
            }
            when (result) {
                is Merged -> result.fields?.let { items[id] = it }
                is SyncConflict -> {
                    conflicts[id] = result
                    result.local?.let { items[id] = it }
                }
            }
        }
        return SyncResult(pin, items, conflicts)
    }

    private suspend fun update(old: SyncVaultManifest?, items: Map<String, Fields>, remote: Map<String, Fields>,
        now: Long, previous: String?, kinds: Map<String, SyncDeltaOperation>): SyncVaultManifest {
        val revision = (old?.manifestRevision ?: 0L) + 1
        require(revision > 0)
        val refs = old?.objects.orEmpty().toMutableMap()
        val tombstones = old?.tombstones.orEmpty().toMutableMap()
        for (id in remote.keys - items.keys) {
            refs.remove(id)
            tombstones[id] = SyncTombstone(revision, now)
        }
        for ((id, fields) in items.filter { it.value != remote[it.key] }) {
            val kind = kinds[id] ?: old?.objects?.get(id)?.type ?: SyncDeltaOperation.UPSERT_ITEM
            require(kind in RECORD_TYPES)
            require(old?.objects?.get(id)?.type?.let { it == kind } != false)
            val ctx = ObjectContext(membership.vaultId, id, membership.epoch, kind)
            val plain = SyncWire.encode(fields)
            val blob = try { keys.encrypt(membership.epochRoot, ctx, plain) } finally { plain.fill(0) }
            transport.putObject(blob.sha256, blob.bytes)
            refs[id] = SyncObjectRef(id, blob.sha256, ctx.type)
            tombstones.remove(id)
        }
        val vector = old?.vector.orEmpty()
        val seq = (vector[identity.deviceId] ?: 0L) + 1
        require(seq > 0)
        return SyncVaultManifest(epoch = membership.epoch, manifestRevision = revision, author = identity.deviceId,
            vector = vector + (identity.deviceId to seq), activeDevices = membership.active,
            revokedDevices = membership.revoked,
            compactionFloor = old?.compactionFloor ?: 0, objects = refs, tombstones = tombstones,
                previousHash = previous)
    }

    private companion object {
        const val HEAD = "passvault_shared_head_v1"
        val RECORD_TYPES = setOf(SyncDeltaOperation.UPSERT_ITEM, SyncDeltaOperation.UPSERT_FOLDER)
    }
}
