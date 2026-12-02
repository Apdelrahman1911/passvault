package com.passvault.core.sync

import com.passvault.core.sync.model.Fields
import com.passvault.core.sync.model.RedactedSyncValue
import com.passvault.core.sync.model.SyncDeltaOperation

/** Bridge to the unlocked local vault. Item edits and the outbox generation advance in one DB transaction. */
interface LocalVaultSyncStore {
    suspend fun snapshot(): LocalSyncSnapshot
    /** Replace the item view and pin together only if no local transaction advanced generation. */
    suspend fun commit(generation: Long, checkpoint: SyncCheckpoint, items: Map<String, Fields>): Boolean
}

class LocalSyncSnapshot(val generation: Long, val checkpoint: SyncCheckpoint?, val items: Map<String, Fields>,
    val recordTypes: Map<String, SyncDeltaOperation> = emptyMap()) : RedactedSyncValue()

/** A failed network call leaves dirty local edits intact. A racing local edit causes a fresh three-way merge. */
class LocalSyncSession(private val engine: SyncEngine, private val store: LocalVaultSyncStore) {
    suspend fun sync(now: Long): SyncResult {
        repeat(5) {
            val snapshot = store.snapshot()
            val result = engine.sync(snapshot.checkpoint, snapshot.items, now, kinds = snapshot.recordTypes)
            if (result.conflicts.isNotEmpty()) return result
            if (store.commit(snapshot.generation, requireNotNull(result.checkpoint), result.items)) return result
        }
        error("Vault advanced during all local transaction attempts")
    }
}
