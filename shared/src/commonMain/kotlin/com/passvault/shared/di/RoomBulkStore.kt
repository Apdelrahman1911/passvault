package com.passvault.shared.di

import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.security.productivity.BulkOperation
import com.passvault.core.security.productivity.BulkStore
import com.passvault.core.security.productivity.BulkWriter

/** The Long tickets are indices into this immutable selection. Room checks the full revision strings. */
internal class BulkSelection(val session: ExpansionSession, revisions: Map<String, String>) {
    val revisions = revisions.toMap()
    val tickets = revisions.keys.withIndex().associate { (i, id) -> id to i.toLong() }
}

internal class RoomBulkStore(
    private val selection: BulkSelection,
    private val repository: Lazy<VaultItemRepository>,
) : BulkStore {
    override suspend fun transaction(block: suspend BulkWriter.() -> Unit) {
        selection.session.requireCurrent()
        val revisions = mutableMapOf<String, String>()
        var operation: BulkOperation? = null
        BulkWriter { id, ticket, change ->
            check(selection.tickets[id] == ticket)
            check(operation == null || operation === change)
            check(revisions.put(id, selection.revisions.getValue(id)) == null)
            operation = change
        }.block()
        operation?.let {
            repository.value.applyBulk(revisions, it, selection.session::requireCurrent)
        }
    }
}
