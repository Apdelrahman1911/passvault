package com.passvault.core.interchange

import com.passvault.core.interchange.model.ConflictResolutionPolicy
import com.passvault.core.interchange.model.DuplicateMatch
import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.ImportPreview
import com.passvault.core.interchange.model.ImportResult
import com.passvault.core.interchange.model.InterchangeFolder
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.Sensitive

data class StoredItem(val id: String, val item: InterchangeItem) : Sensitive()

/** An instance represents one unlocked destination vault. */
interface ImportTargetStore {
    fun snapshot(): List<StoredItem>

    /** Execute exclusively and roll back all writes on any failure, including cancellation. */
    fun transaction(block: ImportWriter.() -> ImportResult): ImportResult
}

interface ImportWriter {
    fun snapshot(): List<StoredItem>
    fun ensureFolder(folder: InterchangeFolder)
    fun create(item: InterchangeItem): String
    fun overwrite(id: String, item: InterchangeItem)
}

private fun InterchangeItem.anchors() = urls.map {
    val value = it.trim()
    val scheme = value.substringBefore("://").lowercase()
    if (scheme in listOf("http", "https")) value.substringAfter("://").takeWhile { c -> c !in "/?#" }
        .substringAfterLast('@').lowercase().removeSuffix(if (scheme == "https") ":443" else ":80")
    else value
}.filter(String::isNotBlank).ifEmpty { listOf("") }

private data class MatchKey(
    val title: String, val username: String?, val type: String, val anchor: String,
) : Sensitive()

private fun InterchangeItem.keys() = anchors().map { MatchKey(title.trim().lowercase(), username, type.name, it) }

private class Index(existing: List<StoredItem>) {
    private val records = mutableMapOf<String, InterchangeItem>()
    private val values = mutableMapOf<MatchKey, MutableSet<String>>()

    init {
        existing.forEach { add(it.id, it.item) }
    }

    fun add(id: String, item: InterchangeItem) {
        records.put(id, item)?.keys()?.forEach { values[it]?.remove(id) }
        item.keys().forEach { values.getOrPut(it) { mutableSetOf() }.add(id) }
    }

    fun matches(item: InterchangeItem) = item.keys().flatMap { values[it].orEmpty() }.distinct()
}

class ImportCoordinator(private val target: ImportTargetStore) {
    fun dryRun(plan: ImportPlan): ImportPreview {
        val index = Index(target.snapshot().map { it.copy(id = "stored/" + it.id) })
        val matches = plan.items.mapIndexedNotNull { ordinal, item ->
            val candidates = index.matches(item)
            if (candidates.isEmpty()) index.add("incoming/" + ordinal, item)
            candidates.takeIf { it.isNotEmpty() }?.let { DuplicateMatch(ordinal, it.size) }
        }
        return ImportPreview(plan.items.groupingBy { it.type }.eachCount(), plan.folders.size, matches, plan.warnings)
    }

    fun commit(plan: ImportPlan, policy: ConflictResolutionPolicy = ConflictResolutionPolicy.SKIP): ImportResult =
        target.transaction {
            val index = Index(snapshot())
            var created = 0
            var updated = 0
            var skipped = 0
            plan.folders.forEach(::ensureFolder)
            for (item in plan.items) {
                val candidates = index.matches(item)
                when {
                    candidates.isEmpty() || policy == ConflictResolutionPolicy.KEEP_BOTH -> {
                        index.add(create(item), item)
                        created++
                    }
                    policy == ConflictResolutionPolicy.SKIP -> skipped++
                    else -> {
                        require(
                            item.title.isNotBlank() &&
                                (item.anchors().any(String::isNotBlank) || !item.username.isNullOrBlank())
                        )
                        val id = candidates.single()
                        overwrite(id, item)
                        index.add(id, item)
                        updated++
                    }
                }
            }
            ImportResult(created, updated, skipped)
        }
}
