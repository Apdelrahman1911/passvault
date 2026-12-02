package com.passvault.core.security.productivity

data class FolderTreeNode(val id: String, val parent: String?, val name: String) {
    override fun toString() = "FolderTreeNode([REDACTED])"
}

/** Immutable tree per vault. A failed move leaves the original snapshot intact. */
class FolderTree(nodes: Collection<FolderTreeNode>) {
    private val byId = nodes.associateBy { it.id }

    init {
        require(byId.size == nodes.size)
        byId.keys.forEach(::ancestors)
    }

    fun breadcrumbs(id: String): List<String> = ancestors(id).asReversed().map { it.name }

    fun move(id: String, parent: String?): FolderTree {
        val moved = byId.getValue(id).copy(parent = parent)
        return FolderTree((byId + (id to moved)).values)
    }

    fun delete(id: String): FolderTree {
        require(id in byId)
        return FolderTree(byId.values.filter { node -> ancestors(node.id).none { it.id == id } })
    }

    private fun ancestors(id: String): List<FolderTreeNode> = buildList {
        val visited = mutableSetOf<String>()
        var current: String? = id
        while (current != null) {
            require(visited.add(current) && size < 32) { "Invalid folder hierarchy" }
            val node = byId.getValue(current)
            add(node)
            current = node.parent
        }
    }
}
