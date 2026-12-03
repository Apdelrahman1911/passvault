package com.passvault.core.interchange

import com.passvault.core.interchange.model.ConflictResolutionPolicy
import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.ImportResult
import com.passvault.core.interchange.model.InterchangeAttachment
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeFolder
import com.passvault.core.interchange.model.InterchangeItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CoordinatorTest {
    @Test
    fun dryRunAndConflictPolicies() {
        val store = TestStore()
        val coordinator = ImportCoordinator(store)
        val item = InterchangeItem("title", username = "user")
        val plan = ImportPlan(listOf(item, item))
        assertEquals(1, coordinator.dryRun(plan).duplicates.size)
        assertEquals(0, store.transactions)
        assertEquals(ImportResult(1, 0, 1), coordinator.commit(plan))
        assertEquals(ImportResult(0, 2, 0), coordinator.commit(plan, ConflictResolutionPolicy.OVERWRITE))
        assertEquals(ImportResult(2, 0, 0), coordinator.commit(plan, ConflictResolutionPolicy.KEEP_BOTH))
        assertFailsWith<IllegalArgumentException> { coordinator.commit(plan, ConflictResolutionPolicy.OVERWRITE) }
    }

    @Test
    fun mappedCsvPreservesMetadataBetweenPreviewAndCommit() {
        val store = TestStore()
        val coordinator = ImportCoordinator(store)
        val names = listOf("title", "folderPath", "tags", "totp", "expiresAt", "attachments", "customFields")
        val mapping = CsvFieldMapping(names.withIndex().associate { it.value to it.index }, delimiter = ';')
        val fields = listOf(
            "fixture", "team/accounts", "one,two", "otpauth://fixture", "123",
            """[{"name":"fixture.txt","contentBase64":"YQ=="}]""",
            """[{"name":"token","value":"fixture","hidden":true}]""",
        )
        val row = fields.joinToString(";") { value -> "\"" + value.replace("\"", "\"\"") + "\"" }
        val source = "a;b;c;d;e;f;g\r\n$row\r\n".encodeToByteArray()
        val plan = InterchangeImporter.parse(source, mapping = mapping)
        assertEquals(1, coordinator.dryRun(plan).folderCount)
        assertEquals(0, store.transactions)
        coordinator.commit(plan)
        val item = store.snapshot().single().item
        assertEquals(plan.items.single(), item)
        assertEquals("team/accounts", item.folderPath)
        assertEquals(listOf("one", "two"), item.tags)
        assertEquals("otpauth://fixture", item.totp)
        assertEquals(123L, item.expiresAt)
        assertEquals(listOf(InterchangeAttachment("fixture.txt", "YQ==")), item.attachments)
        assertEquals(listOf(InterchangeCustomField("token", "fixture", true)), item.customFields)
    }

    @Test
    fun emptyUrlDoesNotAuthorizeTitleOnlyOverwrite() {
        val store = TestStore()
        val coordinator = ImportCoordinator(store)
        val existing = InterchangeItem("same", password = "original")
        coordinator.commit(ImportPlan(listOf(existing)))
        val weakMatch = existing.copy(password = "changed", urls = listOf("   "))
        assertFailsWith<IllegalArgumentException> {
            coordinator.commit(ImportPlan(listOf(weakMatch)), ConflictResolutionPolicy.OVERWRITE)
        }
        assertEquals(existing, store.snapshot().single().item)
    }

    @Test
    fun failureRollsBackAllStagedMutations() {
        val store = TestStore()
        val coordinator = ImportCoordinator(store)
        coordinator.commit(ImportPlan(listOf(InterchangeItem("existing"))))
        val before = store.snapshot()
        store.failOn = "fault"
        assertFailsWith<IllegalStateException> {
            coordinator.commit(ImportPlan(listOf(InterchangeItem("first"), InterchangeItem("fault"))))
        }
        assertEquals(before, store.snapshot())
    }
}

private class TestStore : ImportTargetStore {
    private val saved = mutableListOf<StoredItem>()
    var transactions = 0
    var failOn: String? = null
    override fun snapshot() = saved.toList()
    override fun transaction(block: ImportWriter.() -> ImportResult): ImportResult {
        transactions++
        val pending = saved.toMutableList()
        val writer = object : ImportWriter {
            override fun snapshot() = pending.toList()
            override fun ensureFolder(folder: InterchangeFolder) = Unit
            override fun create(item: InterchangeItem): String {
                check(item.title != failOn)
                val id = pending.size.toString()
                pending.add(StoredItem(id, item))
                return id
            }
            override fun overwrite(id: String, item: InterchangeItem) {
                pending[id.toInt()] = StoredItem(id, item)
            }
        }
        return writer.block().also {
            saved.clear()
            saved.addAll(pending)
        }
    }
}
