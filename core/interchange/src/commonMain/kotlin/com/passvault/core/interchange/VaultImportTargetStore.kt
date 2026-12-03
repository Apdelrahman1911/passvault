package com.passvault.core.interchange

import com.passvault.core.domain.model.Tag
import com.passvault.core.interchange.model.ImportResult
import com.passvault.core.interchange.model.InterchangeFolder
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.Sensitive
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid

/**
 * One destination vault. Read a consistent view of live items, folder paths and tags.
 * publish must reacquire unlocked admission, verify the same session and revision, and apply
 * all changes in ONE durable transaction. A conflict, lock or exception aborts the transaction.
 * Source IDs in interchange fields are provenance only. The supplied StoredItem IDs are local IDs.
 */
interface VaultImportRepository {
    fun read(): VaultImportInventory
    fun publish(expected: VaultImportInventory, changes: VaultImportChanges)
}

class VaultImportInventory(
    val revision: String,
    val items: List<StoredItem>,
    val folders: List<InterchangeFolder>,
    val tags: List<Tag>,
) : Sensitive()

/** Updates replace imported fields only. Destination-only links (including tags) stay attached. */
class VaultImportChanges internal constructor(
    val folders: List<InterchangeFolder>,
    val creates: List<StoredItem>,
    val updates: List<StoredItem>,
) : Sensitive()

class VaultImportTargetStore(private val repository: VaultImportRepository) : ImportTargetStore {
    fun inventory(): VaultImportInventory = sanitized { repository.read() }

    override fun snapshot(): List<StoredItem> = inventory().items

    override fun transaction(block: ImportWriter.() -> ImportResult): ImportResult = sanitized {
        val before = repository.read()
        val writer = StagedImport(before)
        val result = writer.block()
        repository.publish(before, writer.changes())
        result
    }

    private inline fun <T> sanitized(block: () -> T): T = try {
        block()
    } catch (_: CancellationException) {
        throw CancellationException("Import cancelled")
    } catch (_: Exception) {
        throw IllegalStateException("Vault import failed")
    }
}

private class StagedImport(before: VaultImportInventory) : ImportWriter {
    private val items = before.items.associateByTo(linkedMapOf()) { it.id }
    private val paths = before.folders.mapTo(mutableSetOf()) { it.path }
    private val folders = mutableListOf<InterchangeFolder>()
    private val created = linkedSetOf<String>()
    private val updated = linkedSetOf<String>()

    init {
        check(items.size == before.items.size)
    }

    override fun snapshot() = items.values.toList()

    override fun ensureFolder(folder: InterchangeFolder) {
        if (paths.add(folder.path)) folders.add(folder)
    }

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    override fun create(item: InterchangeItem): String {
        val id = Uuid.random().toString()
        check(id !in items)
        created.add(id)
        put(id, item)
        return id
    }

    override fun overwrite(id: String, item: InterchangeItem) {
        check(id in items)
        if (id !in created) updated.add(id)
        put(id, item)
    }

    private fun put(id: String, item: InterchangeItem) {
        item.folder?.let { ensureFolder(InterchangeFolder(it, item.sourceFolderId)) }
        items[id] = StoredItem(id, item)
    }

    fun changes() = VaultImportChanges(folders.toList(), created.map(items::getValue), updated.map(items::getValue))
}
