package com.passvault.core.devtools.mcp

data class Grant(val client: String, val vault: String, val item: String, val operation: String)

internal class McpAcl(grants: Set<Grant>) {
    private val grants = grants.toSet()
    fun permits(request: Grant) = request in grants && request.operation in operations &&
        listOf(request.client, request.vault, request.item).all(identifier::matches)

    fun tools(client: String) = grants.filter { it.client == client && permits(it) }.map { it.operation }.distinct()

    private companion object {
        val identifier = Regex("[a-zA-Z0-9_-]{1,128}")
        val operations = setOf("list_redacted_metadata", "run_with_secret", "sign_ssh", "generate_totp_or_password")
    }
}
