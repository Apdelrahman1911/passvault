package com.passvault.core.interchange

import com.passvault.core.domain.model.Tag
import com.passvault.core.domain.model.TagId
import com.passvault.core.interchange.model.ConflictResolutionPolicy
import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.ImportResult
import com.passvault.core.interchange.model.InterchangeFolder
import com.passvault.core.interchange.model.InterchangeItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class VaultImportTargetStoreTest {
    private val repo = Repository()
    private val target = VaultImportTargetStore(repo)
    private val coordinator = ImportCoordinator(target)
    private val item = InterchangeItem("secret title", username = "user", password = "secret", folder = "Projects")

    @Test
    fun previewSkipAndOverwriteUseStableDestinationIds() {
        val plan = ImportPlan(listOf(item, item))
        assertEquals(1, coordinator.dryRun(plan).duplicates.size)
        assertEquals(0, repo.publications)
        assertEquals(ImportResult(1, 0, 1), coordinator.commit(plan))
        val original = target.snapshot().single()
        val changed = item.copy(password = "replacement")
        assertEquals(ImportResult(0, 0, 1), coordinator.commit(ImportPlan(listOf(changed))))
        assertEquals(original, target.snapshot().single())
        assertEquals(ImportResult(0, 1, 0),
            coordinator.commit(ImportPlan(listOf(changed)), ConflictResolutionPolicy.OVERWRITE))
        assertEquals(StoredItem(original.id, changed), target.snapshot().single())
        assertEquals(listOf(InterchangeFolder("Projects")), target.inventory().folders)
        assertEquals("existing", target.inventory().tags.single().name)
        assertFalse(target.inventory().toString().contains("secret"))
    }

    @Test
    fun failureAfterStagedFolderCreateAndOverwriteDiscardsAllChanges() {
        coordinator.commit(ImportPlan(listOf(item)))
        val before = target.inventory()
        val error = assertFailsWith<IllegalStateException> {
            target.transaction {
                create(item.copy(folder = "private folder"))
                overwrite(before.items.single().id, item.copy(password = "replacement"))
                error("secret title")
            }
        }
        assertEquals(before, target.inventory())
        assertFalse(error.toString().contains("secret title"))
        assertNull(error.cause)
        repo.failPublication = true
        assertFailsWith<IllegalStateException> {
            coordinator.commit(ImportPlan(listOf(item.copy(password = "replacement"), item.copy(title = "new"))),
                ConflictResolutionPolicy.OVERWRITE)
        }
        assertEquals(before, target.inventory())
    }

    @Test
    fun stalePreviewCannotOverwriteConcurrentCommit() {
        assertFailsWith<IllegalStateException> {
            target.transaction {
                create(item)
                coordinator.commit(ImportPlan(listOf(item.copy(title = "concurrent"))))
                ImportResult(1, 0, 0)
            }
        }
        assertEquals("concurrent", target.snapshot().single().item.title)
    }

    private class Repository : VaultImportRepository {
        var publications = 0
        var failPublication = false
        private var state = VaultImportInventory(
            "0", emptyList(), emptyList(), listOf(Tag(TagId("1"), "existing", null)),
        )
        override fun read() = state
        override fun publish(expected: VaultImportInventory, changes: VaultImportChanges) {
            check(state.revision == expected.revision)
            val rows = state.items.associateByTo(linkedMapOf()) { it.id }
            changes.creates.forEach { check(rows.put(it.id, it) == null) }
            changes.updates.forEach { check(rows.put(it.id, it) != null) }
            check(!failPublication)
            publications++
            state = VaultImportInventory(publications.toString(), rows.values.toList(), state.folders + changes.folders,
                state.tags)
        }
    }
}
