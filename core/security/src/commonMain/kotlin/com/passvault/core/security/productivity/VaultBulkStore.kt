package com.passvault.core.security.productivity

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class BulkItem(
    val id: String,
    val revision: Long,
    val folder: String?,
    val tags: Set<String>,
    val trashed: Boolean,
) {
    override fun toString() = "BulkItem([REDACTED])"
}

/** Per-vault implementation for an unlocked workspace snapshot. */
class VaultBulkStore(items: Collection<BulkItem>, folders: Set<String>) : BulkStore {
    private val folders = folders.toSet()
    private var records = items.associate { it.id to it.copy(tags = it.tags.toSet()) }
    private val mutex = Mutex()

    init {
        require(records.size == items.size)
    }

    suspend fun snapshot(): List<BulkItem> = mutex.withLock { records.values.map { it.copy(tags = it.tags.toSet()) } }

    override suspend fun transaction(block: suspend BulkWriter.() -> Unit) = mutex.withLock {
        val next = records.toMutableMap()
        BulkWriter { id, revision, operation ->
            val item = next.getValue(id)
            check(item.revision == revision && revision < Long.MAX_VALUE)
            val updated = when (operation) {
                is BulkOperation.Move -> {
                    require(operation.folder == null || operation.folder in folders)
                    item.copy(folder = operation.folder)
                }
                is BulkOperation.AddTag -> item.copy(tags = item.tags + operation.tag)
                is BulkOperation.RemoveTag -> item.copy(tags = item.tags - operation.tag)
                BulkOperation.Trash -> item.copy(trashed = true)
                BulkOperation.Restore -> item.copy(trashed = false)
            }
            next[id] = updated.copy(revision = revision + 1)
        }.block()
        currentCoroutineContext().ensureActive()
        records = next.toMap()
    }
}
