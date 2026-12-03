package com.passvault.core.security.productivity

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

sealed interface BulkOperation {
    data class Move(val folder: String?) : BulkOperation {
        override fun toString() = "Move([REDACTED])"
    }
    class AddTag(val tag: String) : BulkOperation
    class RemoveTag(val tag: String) : BulkOperation
    data object Trash : BulkOperation
    data object Restore : BulkOperation
}

/** Per-vault store checks expected revision on each update and rolls back if the block throws. */
interface BulkStore {
    suspend fun transaction(block: suspend BulkWriter.() -> Unit)
}

fun interface BulkWriter {
    suspend fun apply(id: String, revision: Long, operation: BulkOperation)
}

class BulkOperationsCoordinator(private val store: BulkStore) {
    suspend fun apply(revisions: Map<String, Long>, operation: BulkOperation, progress: (Int, Int) -> Unit) {
        store.transaction {
            val context = currentCoroutineContext()
            revisions.entries.forEachIndexed { index, (id, revision) ->
                context.ensureActive()
                apply(id, revision, operation)
                progress(index + 1, revisions.size)
            }
            context.ensureActive()
        }
    }
}
