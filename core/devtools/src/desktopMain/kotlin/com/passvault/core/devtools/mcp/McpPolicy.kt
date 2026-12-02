package com.passvault.core.devtools.mcp

class McpPolicy(
    enabled: Boolean = false,
    grants: Set<Grant> = emptySet(),
    val allowSecretRead: Boolean = false,
) {
    @Volatile var enabled = enabled
        private set
    internal val budget = McpBudget()

    fun revoke() { enabled = false }

    private val acl = McpAcl(grants)
    fun permits(request: Grant) = enabled && acl.permits(request)

    fun tools(client: String) = if (enabled) acl.tools(client) else emptyList()
}

internal class McpBudget {
    private val requests = mutableMapOf<String, ArrayDeque<Long>>()
    private val privileged = mutableMapOf<String, ArrayDeque<Long>>()
    private val items = mutableMapOf<String, MutableMap<String, Long>>()
    private val pending = mutableSetOf<String>()

    @Synchronized
    fun admit(client: String, now: Long): Boolean {
        val times = requests.getOrPut(client) { ArrayDeque() }
        return debit(times, now, 30)
    }

    @Synchronized
    fun begin(grant: Grant, now: Long, sensitive: Boolean): Boolean {
        val recent = items.getOrPut(grant.client) { mutableMapOf() }
        recent.entries.removeIf { it.value <= now - 600_000 }
        val item = "${grant.vault}/${grant.item}"
        if (item !in recent && recent.size >= 10) return false
        recent[item] = now
        return !sensitive || (grant.client !in pending &&
            debit(privileged.getOrPut(grant.client) { ArrayDeque() }, now, 5) && pending.add(grant.client))
    }

    @Synchronized
    fun finish(client: String) { pending.remove(client) }

    private fun debit(times: ArrayDeque<Long>, now: Long, limit: Int): Boolean {
        while (times.isNotEmpty() && times.first() <= now - 60_000) times.removeFirst()
        if (times.size >= limit) return false
        times.addLast(now)
        return true
    }
}
