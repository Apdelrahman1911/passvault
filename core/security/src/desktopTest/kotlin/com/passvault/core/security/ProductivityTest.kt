package com.passvault.core.security

import com.passvault.core.security.productivity.BulkItem
import com.passvault.core.security.productivity.VaultBulkStore
import com.passvault.core.security.productivity.BulkOperation
import com.passvault.core.security.productivity.BulkOperationsCoordinator
import com.passvault.core.security.productivity.BulkStore
import com.passvault.core.security.productivity.BulkWriter
import com.passvault.core.security.productivity.FolderTree
import com.passvault.core.security.productivity.FolderTreeNode
import com.passvault.core.security.productivity.GlobalVaultSearchEngine
import com.passvault.core.security.productivity.ScheduledBackupPlanner
import com.passvault.core.security.productivity.SearchItem
import com.passvault.core.security.productivity.VerifiedSnapshot
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProductivityTest {
    @Test
    fun lockedVaultExcludedBeforeTokenSearch() = runTest {
        val items = listOf(
            SearchItem("a", "1", "Work", "login", notes = "hello"),
            SearchItem("b", "2", "Work", "login", tags = setOf("Hello"), favorite = true),
            SearchItem("a", "3", "Work", "login", url = "hello", favorite = true),
        )
        val engine = GlobalVaultSearchEngine()
        val active = engine.openUnlockedVault("a")
        val closed = engine.openUnlockedVault("b")
        engine.replace(active, items.asSequence().filter { it.vault == "a" })
        engine.replace(closed, items.asSequence().filter { it.vault == "b" })
        engine.close(closed)
        assertFails { engine.replace(closed, emptySequence()) }
        val hits = engine.search("work HELLO")
        assertEquals(listOf("a" to "3", "a" to "1"), hits)
        assertFalse("Work" in items.first().toString())
    }

    @Test
    fun treeMovesRejectCyclesAndDeleteDescendants() {
        val tree = FolderTree(listOf(FolderTreeNode("1", null, "A"), FolderTreeNode("2", "1", "B")))
        assertFails { tree.move("1", "2") }
        assertEquals(listOf("A", "B"), tree.breadcrumbs("2"))
        assertEquals(listOf("B"), tree.move("2", null).breadcrumbs("2"))
        assertFails { tree.delete("1").breadcrumbs("2") }
    }

    @Test
    fun cancellationLeavesBulkSnapshotUnchanged() = runTest {
        var stored = emptySet<String>()
        val coordinator = BulkOperationsCoordinator(object : BulkStore {
            override suspend fun transaction(block: suspend BulkWriter.() -> Unit) {
                val staged = stored.toMutableSet()
                BulkWriter { id, _, _ -> staged.add(id) }.block()
                stored = staged
            }
        })
        val ids = mapOf("a" to 1L, "b" to 2L)
        assertFails { coordinator.apply(ids, BulkOperation.Trash) { _, _ -> error("cancel") } }
        assertTrue(stored.isEmpty())
        coordinator.apply(ids, BulkOperation.Trash) { _, _ -> }
        assertEquals(ids.keys, stored)
    }

    @Test
    fun bulkMovesTagsAndTrashValidateRevisionsAtomically() = runTest {
        val store = VaultBulkStore(listOf(BulkItem("one", 0, null, emptySet(), false)), setOf("folder"))
        val coordinator = BulkOperationsCoordinator(store)
        suspend fun apply(operation: BulkOperation) {
            val revision = store.snapshot().single().revision
            coordinator.apply(mapOf("one" to revision), operation) { _, _ -> }
        }
        apply(BulkOperation.Move("folder"))
        apply(BulkOperation.AddTag("blue"))
        assertEquals(setOf("blue"), store.snapshot().single().tags)
        apply(BulkOperation.Trash)
        assertTrue(store.snapshot().single().trashed)
        apply(BulkOperation.Restore)
        apply(BulkOperation.RemoveTag("blue"))
        val previous = store.snapshot()
        assertFails { coordinator.apply(mapOf("one" to 1), BulkOperation.Trash) { _, _ -> } }
        assertFails { apply(BulkOperation.Move("missing")) }
        assertEquals(previous, store.snapshot())
        assertEquals(BulkItem("one", 5, "folder", emptySet(), false), previous.single())
    }

    @Test
    fun retentionPreservesMinimumAfterLongAbsence() {
        val planner = ScheduledBackupPlanner(7, 3, 2)
        val snapshots = (1..5).map { VerifiedSnapshot(it.toString(), it.toLong()) }
        assertEquals(listOf("1", "2"), planner.prune(snapshots, 6))
        assertEquals(listOf("1", "2", "3"), planner.prune(snapshots, 30L * 86_400_000))
        assertFalse(planner.verifyChecksum(byteArrayOf(3).inputStream(), ByteArray(32)))
    }
}
