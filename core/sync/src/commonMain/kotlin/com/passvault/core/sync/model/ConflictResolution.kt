package com.passvault.core.sync.model

import com.passvault.core.sync.SyncCheckpoint
import com.passvault.core.sync.SyncEngine
import com.passvault.core.sync.SyncResult

class ConflictDecision(val policy: ResolutionPolicy, val manual: Fields? = null, val copyId: String? = null)

class ResolvedChanges(
    val checkpoint: SyncCheckpoint,
    val items: Map<String, Fields>,
    val restored: Set<String>,
    val kinds: Map<String, SyncDeltaOperation> = emptyMap(),
) {
    suspend fun publish(engine: SyncEngine, now: Long) = engine.sync(checkpoint, items, now, restored, kinds)
}

/** Bind all decisions to the observed head. A subsequent CAS conflict triggers another merge. */
fun SyncResult.resolve(decisions: Map<String, ConflictDecision>): ResolvedChanges {
    require(conflicts.keys == decisions.keys)
    val merged = items.toMutableMap()
    val restored = mutableSetOf<String>()
    val resolvedKinds = kinds.toMutableMap()
    for ((id, conflict) in conflicts) {
        val decision = decisions.getValue(id)
        val result = conflict.resolve(decision.policy, decision.manual)
        if (result.primary == null) merged.remove(id) else {
            merged[id] = result.primary
            if (conflict.remote == null) restored.add(id)
        }
        result.copy?.let { copy ->
            val copyId = requireNotNull(decision.copyId)
            require(copyId !in merged && copyId !in conflicts && copyId !in requireNotNull(checkpoint).base)
            merged[copyId] = copy
            kinds[id]?.let { resolvedKinds[copyId] = it }
        }
    }
    return ResolvedChanges(requireNotNull(checkpoint), merged, restored, resolvedKinds)
}
