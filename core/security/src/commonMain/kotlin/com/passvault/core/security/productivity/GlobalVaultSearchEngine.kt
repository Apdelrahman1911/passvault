package com.passvault.core.security.productivity

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SearchItem(
    val vault: String,
    val id: String,
    val title: String,
    val type: String,
    val username: String = "",
    val url: String = "",
    val notes: String = "",
    val tags: Set<String> = emptySet(),
    val favorite: Boolean = false,
    val lastUsed: Long = 0,
) {
    internal fun text() = listOf(title, username, url, notes, type).plus(tags).joinToString(" ").lowercase()
    override fun toString() = "SearchItem([REDACTED])"
}

/** Tokens identify one unlocked session. Reopening the same vault invalidates its previous token. */
class SearchSession internal constructor(internal val vault: String)

class GlobalVaultSearchEngine {
    private class IndexedItem(val item: SearchItem, val text: String)
    private class Shard(val session: SearchSession, val items: List<IndexedItem>)

    private val mutex = Mutex()
    private val shards = mutableMapOf<String, Shard>()

    suspend fun openUnlockedVault(vault: String): SearchSession = mutex.withLock {
        SearchSession(vault).also { shards[vault] = Shard(it, emptyList()) }
    }

    suspend fun replace(session: SearchSession, items: Sequence<SearchItem>) = mutex.withLock {
        check(shards[session.vault]?.session === session) { "Vault session expired" }
        val index = items.map { item ->
            require(item.vault == session.vault)
            IndexedItem(item, item.text())
        }.toList()
        shards[session.vault] = Shard(session, index)
    }

    suspend fun close(session: SearchSession) = mutex.withLock {
        if (shards[session.vault]?.session === session) shards.remove(session.vault)
        Unit
    }

    suspend fun search(query: String, types: Set<String> = emptySet()): List<Pair<String, String>> = mutex.withLock {
        val tokens = query.lowercase().split(Regex("\\s+")).filter(String::isNotEmpty)
        shards.values.asSequence().flatMap { it.items }
            .filter { entry -> types.isEmpty() || entry.item.type in types }
            .filter { entry -> tokens.all(entry.text::contains) }.map { it.item }
            .sortedWith(compareByDescending<SearchItem> { it.title.equals(query, ignoreCase = true) }
                .thenByDescending { it.favorite }.thenByDescending { it.lastUsed }
                .thenBy { it.title.lowercase() }.thenBy { it.vault }.thenBy { it.id })
            .map { it.vault to it.id }.toList()
    }
}
