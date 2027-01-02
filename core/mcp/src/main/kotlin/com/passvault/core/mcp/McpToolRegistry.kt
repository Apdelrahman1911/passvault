package com.passvault.core.mcp

import com.passvault.core.domain.mcp.McpScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class McpToolSpec(
    val name: String,
    val description: String,
    val requiredScope: McpScope?,
    val requiredAnyScopes: Set<McpScope> = setOfNotNull(requiredScope),
    val readOnly: Boolean,
    val destructive: Boolean,
    val idempotent: Boolean,
    val openWorld: Boolean,
    val inputSchema: JsonObject,
) {
    fun toWireJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        put("inputSchema", inputSchema)
        put(
            "annotations",
            buildJsonObject {
                put("readOnlyHint", readOnly)
                put("destructiveHint", destructive)
                put("idempotentHint", idempotent)
                put("openWorldHint", openWorld)
            },
        )
    }
}

internal data class McpResourceSpec(
    val uri: String,
    val name: String,
    val description: String,
    val mimeType: String = "application/json",
) {
    fun toWireJson(): JsonObject = buildJsonObject {
        put("uri", uri)
        put("name", name)
        put("description", description)
        put("mimeType", mimeType)
    }
}

/** Registry of all PassVault headless MCP tools and read-only resources with strict JSON Schemas. */
internal object McpToolRegistry {
    val resources: List<McpResourceSpec> = listOf(
        McpResourceSpec(
            uri = "passvault://vault/status",
            name = "Vault Status",
            description = "Token policy, scopes, accessible vault handles, and expiration status.",
        ),
        McpResourceSpec(
            uri = "passvault://vault/summary",
            name = "Vault Summary",
            description = "Redacted item, folder, tag, and trash counts for the default authorized vault.",
        ),
        McpResourceSpec(
            uri = "passvault://vault/health",
            name = "Vault Health",
            description = "Redacted password health dashboard score and issue summary.",
        ),
    )

    val tools: List<McpToolSpec> =
        vaultReadTools() + itemReadTools() + itemWriteTools() + itemTrashTools() + itemRevisionTools() +
            attachmentTools() + secretUsageTools() + folderTools() + tagTools() + trashTools() +
            generatorAndHealthTools()

    private val byName: Map<String, McpToolSpec> = tools.associateBy { it.name }

    fun findTool(name: String): McpToolSpec? = byName[name]

    private fun vaultReadTools(): List<McpToolSpec> = listOf(
        readTool(
            name = "vault_info",
            desc = "Return authorized vault handles, token preset, scopes, and expiration metadata.",
            scope = null,
            schema = objSchema("vault" to strProp("Optional vault handle")),
        ),
        readTool(
            name = "vault_list",
            desc = "List all vault handles accessible to the current MCP token.",
            scope = McpScope.READ_METADATA,
            schema = objSchema(),
        ),
        readTool(
            name = "item_list",
            desc = "List redacted vault item summaries with optional type/folder/tag/favorite filters.",
            scope = McpScope.READ_METADATA,
            schema = objSchema(
                "vault" to strProp("Vault handle"),
                "type" to strProp("Optional VaultItemType filter"),
                "folderId" to strProp("Optional folder ID filter"),
                "tagId" to strProp("Optional tag ID filter"),
                "favoriteOnly" to boolProp("Return only favorite items"),
                "limit" to intProp("Page size (1..100, default 50)"),
                "cursor" to strProp("Pagination cursor from previous response"),
            ),
        ),
    )

    private fun itemReadTools(): List<McpToolSpec> = listOf(
        readTool(
            name = "item_search",
            desc = "Search redacted vault item summaries by title, type, or tags.",
            scope = McpScope.READ_METADATA,
            schema = objSchema(
                "query" to strProp("Case-insensitive search query"),
                "vault" to strProp("Vault handle"),
                "type" to strProp("Optional VaultItemType filter"),
                "limit" to intProp("Max results (1..100, default 50)"),
                required = listOf("query"),
            ),
        ),
        readTool(
            name = "item_get_metadata",
            desc = "Get redacted metadata and available field names for one item without secret values.",
            scope = McpScope.READ_METADATA,
            schema = objSchema(
                "itemId" to strProp("Item ID"),
                "vault" to strProp("Vault handle"),
                required = listOf("itemId"),
            ),
        ),
        readTool(
            name = "item_get",
            desc = "Read a full decrypted vault item across any of PassVault's 18 item types.",
            scope = McpScope.READ_SECRETS,
            schema = objSchema(
                "itemId" to strProp("Item ID"),
                "vault" to strProp("Vault handle"),
                "includeRevisions" to boolProp("Include revision IDs"),
                required = listOf("itemId"),
            ),
        ),
        readTool(
            name = "totp_generate",
            desc = "Generate the current RFC 6238 TOTP code and remaining validity seconds for a login item.",
            scope = McpScope.USE_SECRETS,
            schema = objSchema(
                "itemId" to strProp("Login item ID with TOTP configured"),
                "vault" to strProp("Vault handle"),
                required = listOf("itemId"),
            ),
        ),
    )

    private fun itemWriteTools(): List<McpToolSpec> = listOf(
        writeTool(
            name = "item_create",
            desc = "Create a new encrypted vault item of any of PassVault's 18 supported types.",
            scope = McpScope.CREATE,
            destructive = false,
            idempotent = false,
            schema = objSchema(
                "type" to strProp("VaultItemType (e.g. LOGIN, API_KEY, SSH_KEY, DATABASE_CREDENTIAL)"),
                "title" to strProp("Item title"),
                "data" to freeObjProp("Type-specific payload object"),
                "notes" to strProp("Optional notes"),
                "customFields" to arrProp("Optional custom fields [{name, value, isSecret}]"),
                "folderId" to strProp("Optional folder ID"),
                "tags" to arrProp("Optional list of tag IDs"),
                "favorite" to boolProp("Favorite flag"),
                "expiresAt" to intProp("Optional expiration epoch milliseconds"),
                "vault" to strProp("Vault handle"),
                required = listOf("type", "title"),
            ),
        ),
        writeTool(
            name = "item_update",
            desc = "Update an existing vault item with optimistic revision check.",
            scope = McpScope.UPDATE,
            destructive = false,
            idempotent = true,
            schema = objSchema(
                "itemId" to strProp("Item ID"),
                "expectedRevision" to strProp("Optional expected revision for conflict detection"),
                "title" to strProp("Updated title"),
                "data" to freeObjProp("Updated type-specific payload"),
                "notes" to strProp("Updated notes"),
                "customFields" to arrProp("Updated custom fields"),
                "folderId" to strProp("Updated folder ID"),
                "tags" to arrProp("Updated tag IDs"),
                "favorite" to boolProp("Updated favorite flag"),
                "expiresAt" to intProp("Updated expiration epoch milliseconds"),
                "vault" to strProp("Vault handle"),
                required = listOf("itemId"),
            ),
        ),
    )

    private fun itemTrashTools(): List<McpToolSpec> = listOf(
        writeTool(
            name = "item_trash",
            desc = "Move a vault item into Trash (recoverable for 30 days by default).",
            scope = McpScope.TRASH,
            destructive = true,
            idempotent = true,
            schema = objSchema(
                "itemId" to strProp("Item ID"),
                "retentionDays" to intProp("Trash retention days (1..90, default 30)"),
                "vault" to strProp("Vault handle"),
                required = listOf("itemId"),
            ),
        ),
        writeTool(
            name = "item_restore",
            desc = "Restore a previously trashed vault item back to active items.",
            scope = McpScope.TRASH,
            destructive = false,
            idempotent = true,
            schema = objSchema(
                "itemId" to strProp("Trashed item ID"),
                "vault" to strProp("Vault handle"),
                required = listOf("itemId"),
            ),
        ),
        writeTool(
            name = "item_delete_permanent",
            desc = "Permanently delete a trashed item (requires PERMANENT_DELETE scope).",
            scope = McpScope.PERMANENT_DELETE,
            destructive = true,
            idempotent = true,
            schema = objSchema(
                "itemId" to strProp("Trashed item ID"),
                "vault" to strProp("Vault handle"),
                required = listOf("itemId"),
            ),
        ),
    )

    private fun itemRevisionTools(): List<McpToolSpec> = listOf(
        readTool(
            name = "item_revisions",
            desc = "List historical revision IDs for a vault item.",
            scope = McpScope.READ_METADATA,
            schema = objSchema(
                "itemId" to strProp("Item ID"),
                "vault" to strProp("Vault handle"),
                required = listOf("itemId"),
            ),
        ),
        writeTool(
            name = "item_restore_revision",
            desc = "Restore an item to a previous historical revision.",
            scope = McpScope.UPDATE,
            destructive = false,
            idempotent = true,
            schema = objSchema(
                "itemId" to strProp("Item ID"),
                "revision" to strProp("Historical revision ID"),
                "vault" to strProp("Vault handle"),
                required = listOf("itemId", "revision"),
            ),
        ),
        writeTool(
            name = "item_duplicate",
            desc = "Duplicate an active vault item within the same vault.",
            scope = McpScope.CREATE,
            destructive = false,
            idempotent = false,
            schema = objSchema(
                "itemId" to strProp("Source item ID"),
                "vault" to strProp("Vault handle"),
                required = listOf("itemId"),
            ),
        ),
    )

    private fun attachmentTools(): List<McpToolSpec> = listOf(
        readTool(
            name = "attachment_list",
            desc = "List encrypted binary attachment metadata for an item without returning file bytes.",
            scope = McpScope.READ_METADATA,
            schema = objSchema(
                "itemId" to strProp("Vault item ID"),
                "vault" to strProp("Vault handle"),
                required = listOf("itemId"),
            ),
        ),
        attachmentUploadSpec(),
        attachmentDownloadSpec(),
        attachmentDeleteSpec(),
    )

    private fun attachmentUploadSpec() = McpToolSpec(
        name = "attachment_upload",
        description = "Stream-encrypt a local regular file into an item attachment (path-only, no Base64).",
        requiredScope = null,
        requiredAnyScopes = setOf(McpScope.CREATE, McpScope.UPDATE),
        readOnly = false,
        destructive = false,
        idempotent = false,
        openWorld = false,
        inputSchema = objSchema(
            "itemId" to strProp("Target vault item ID"),
            "sourcePath" to strProp("Absolute path to a local regular file (no symlinks)"),
            "fileName" to strProp("Optional stored filename override"),
            "mimeType" to strProp("Optional MIME type hint"),
            "vault" to strProp("Vault handle"),
            required = listOf("itemId", "sourcePath"),
        ),
    )

    private fun attachmentDownloadSpec() = McpToolSpec(
        name = "attachment_download",
        description = "Stream-decrypt an item attachment to an owner-only local file (path-only, blind-safe).",
        requiredScope = null,
        requiredAnyScopes = setOf(McpScope.USE_SECRETS, McpScope.READ_SECRETS),
        readOnly = false,
        destructive = false,
        idempotent = true,
        openWorld = false,
        inputSchema = objSchema(
            "itemId" to strProp("Vault item ID"),
            "attachmentId" to strProp("Attachment ID to download"),
            "outputPath" to strProp("Absolute local destination file path"),
            "overwrite" to boolProp("Allow replacing an existing regular file (default false)"),
            "vault" to strProp("Vault handle"),
            required = listOf("itemId", "attachmentId", "outputPath"),
        ),
    )

    private fun attachmentDeleteSpec() = McpToolSpec(
        name = "attachment_delete",
        description = "Delete an encrypted attachment and clean up its blob (requires confirm=true).",
        requiredScope = null,
        requiredAnyScopes = setOf(McpScope.UPDATE, McpScope.PERMANENT_DELETE),
        readOnly = false,
        destructive = true,
        idempotent = true,
        openWorld = false,
        inputSchema = objSchema(
            "itemId" to strProp("Vault item ID"),
            "attachmentId" to strProp("Attachment ID to delete"),
            "confirm" to boolProp("Must be true to confirm deletion"),
            "vault" to strProp("Vault handle"),
            required = listOf("itemId", "attachmentId", "confirm"),
        ),
    )

    private fun secretUsageTools(): List<McpToolSpec> = listOf(
        McpToolSpec(
            name = "secret_run_command",
            description = "Run a local executable injecting vault secrets as env vars and scrubbing stdout/stderr.",
            requiredScope = McpScope.USE_SECRETS,
            readOnly = false,
            destructive = false,
            idempotent = false,
            openWorld = true,
            inputSchema = objSchema(
                "command" to arrProp("Executable argv list starting with an absolute path"),
                "env" to freeObjProp("Map of ENV_NAME -> pv://<itemId>/<field>"),
                "timeoutSeconds" to intProp("Timeout in seconds (1..60, default 30)"),
                "maxOutputBytes" to intProp("Max returned output bytes (default 65536)"),
                "vault" to strProp("Vault handle"),
                required = listOf("command", "env"),
            ),
        ),
        McpToolSpec(
            name = "secret_render_file",
            description = "Render {{pv://<itemId>/<field>}} placeholders directly into a 0600 file on disk.",
            requiredScope = McpScope.USE_SECRETS,
            readOnly = false,
            destructive = false,
            idempotent = true,
            openWorld = false,
            inputSchema = objSchema(
                "template" to strProp("Template containing {{pv://<itemId>/<field>}} placeholders"),
                "outputPath" to strProp("Absolute destination file path"),
                "overwrite" to boolProp("Overwrite existing file (default false)"),
                "vault" to strProp("Vault handle"),
                required = listOf("template", "outputPath"),
            ),
        ),
        McpToolSpec(
            name = "secret_http_request",
            description = "Execute an HTTPS request injecting {{pv://<itemId>/<field>}} placeholders with SSRF guards.",
            requiredScope = McpScope.USE_SECRETS,
            readOnly = false,
            destructive = false,
            idempotent = false,
            openWorld = true,
            inputSchema = objSchema(
                "method" to strProp("HTTP method (GET, POST, PUT, PATCH, DELETE, HEAD)"),
                "url" to strProp("HTTPS URL (supports {{pv://<itemId>/<field>}} placeholders)"),
                "headers" to freeObjProp("Optional request headers map"),
                "body" to strProp("Optional UTF-8 request body"),
                "timeoutSeconds" to intProp("Timeout in seconds (1..30, default 15)"),
                "maxResponseBytes" to intProp("Max response bytes (default 65536)"),
                "followRedirects" to boolProp("Follow up to 3 HTTPS redirects with SSRF checks (default false)"),
                "vault" to strProp("Vault handle"),
                required = listOf("method", "url"),
            ),
        ),
    )

    private fun folderTools(): List<McpToolSpec> = listOf(
        readTool(
            name = "folder_list",
            desc = "List folders in the authorized vault.",
            scope = McpScope.READ_METADATA,
            schema = objSchema("vault" to strProp("Vault handle")),
        ),
        writeTool(
            name = "folder_save",
            desc = "Create or update a vault folder.",
            scope = McpScope.ORGANIZE,
            destructive = false,
            idempotent = true,
            schema = objSchema(
                "name" to strProp("Folder name"),
                "folderId" to strProp("Optional existing folder ID to update"),
                "parentId" to strProp("Optional parent folder ID"),
                "icon" to strProp("Optional icon/emoji"),
                "sortOrder" to intProp("Optional non-negative sort order"),
                "vault" to strProp("Vault handle"),
                required = listOf("name"),
            ),
        ),
        writeTool(
            name = "folder_delete",
            desc = "Delete a vault folder (items are preserved and moved out of the folder).",
            scope = McpScope.ORGANIZE,
            destructive = true,
            idempotent = true,
            schema = objSchema(
                "folderId" to strProp("Folder ID to delete"),
                "vault" to strProp("Vault handle"),
                required = listOf("folderId"),
            ),
        ),
    )

    private fun tagTools(): List<McpToolSpec> = listOf(
        readTool(
            name = "tag_list",
            desc = "List tags in the authorized vault.",
            scope = McpScope.READ_METADATA,
            schema = objSchema("vault" to strProp("Vault handle")),
        ),
        writeTool(
            name = "tag_save",
            desc = "Create or update a vault tag.",
            scope = McpScope.ORGANIZE,
            destructive = false,
            idempotent = true,
            schema = objSchema(
                "name" to strProp("Tag name"),
                "tagId" to strProp("Optional existing tag ID to update"),
                "color" to strProp("Optional hex color"),
                "vault" to strProp("Vault handle"),
                required = listOf("name"),
            ),
        ),
        writeTool(
            name = "tag_delete",
            desc = "Delete a tag and detach it from items.",
            scope = McpScope.ORGANIZE,
            destructive = true,
            idempotent = true,
            schema = objSchema(
                "tagId" to strProp("Tag ID to delete"),
                "vault" to strProp("Vault handle"),
                required = listOf("tagId"),
            ),
        ),
    )

    private fun trashTools(): List<McpToolSpec> = listOf(
        readTool(
            name = "trash_list",
            desc = "List redacted summaries of items currently in Trash.",
            scope = McpScope.READ_METADATA,
            schema = objSchema(
                "vault" to strProp("Vault handle"),
                "limit" to intProp("Page size (1..100, default 50)"),
                "cursor" to strProp("Pagination cursor"),
            ),
        ),
        writeTool(
            name = "trash_empty",
            desc = "Permanently delete all items currently in Trash.",
            scope = McpScope.PERMANENT_DELETE,
            destructive = true,
            idempotent = true,
            schema = objSchema("vault" to strProp("Vault handle")),
        ),
    )

    private fun generatorAndHealthTools(): List<McpToolSpec> = listOf(
        readTool(
            name = "generate_secret",
            desc = "Generate a cryptographically random password, passphrase, or username/email alias.",
            scope = McpScope.GENERATE,
            schema = objSchema(
                "mode" to strProp("password | passphrase | username (default password)"),
                "length" to intProp("Password length (8..128) or alphanumeric username length"),
                "includeUppercase" to boolProp("Include A-Z (default true)"),
                "includeLowercase" to boolProp("Include a-z (default true)"),
                "includeNumbers" to boolProp("Include 0-9 (default true)"),
                "includeSymbols" to boolProp("Include symbols (default true)"),
                "excludeAmbiguous" to boolProp("Exclude 0O1lI (default false)"),
                "wordCount" to intProp("Passphrase word count (6..12, default 8)"),
                "separator" to strProp("Passphrase separator (default '-')"),
                "usernameMode" to strProp("alphanumeric | pronounceable | plus_address | catch_all | alias"),
                "user" to strProp("Base user for plus_address/alias"),
                "site" to strProp("Site label for plus_address/catch_all/alias"),
                "domain" to strProp("Domain for plus_address/catch_all/alias"),
                "pattern" to strProp("Custom alias pattern containing {random}"),
                "vault" to strProp("Vault handle"),
            ),
        ),
        readTool(
            name = "health_audit",
            desc = "Run headless password health analysis and return redacted findings and scores.",
            scope = McpScope.HEALTH_AUDIT,
            schema = objSchema(
                "staleAfterDays" to intProp("Stale password threshold in days (default 365)"),
                "vault" to strProp("Vault handle"),
            ),
        ),
    )

    private fun readTool(name: String, desc: String, scope: McpScope?, schema: JsonObject) = McpToolSpec(
        name = name,
        description = desc,
        requiredScope = scope,
        readOnly = true,
        destructive = false,
        idempotent = true,
        openWorld = false,
        inputSchema = schema,
    )

    @Suppress("LongParameterList")
    private fun writeTool(
        name: String,
        desc: String,
        scope: McpScope,
        destructive: Boolean,
        idempotent: Boolean,
        schema: JsonObject,
    ) = McpToolSpec(
        name = name,
        description = desc,
        requiredScope = scope,
        readOnly = false,
        destructive = destructive,
        idempotent = idempotent,
        openWorld = false,
        inputSchema = schema,
    )

    private fun objSchema(
        vararg properties: Pair<String, JsonObject>,
        required: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { properties.forEach { (k, v) -> put(k, v) } })
        if (required.isNotEmpty()) {
            put("required", JsonArray(required.map(::JsonPrimitive)))
        }
        put("additionalProperties", false)
    }

    private fun strProp(desc: String) = buildJsonObject { put("type", "string"); put("description", desc) }
    private fun intProp(desc: String) = buildJsonObject { put("type", "integer"); put("description", desc) }
    private fun boolProp(desc: String) = buildJsonObject { put("type", "boolean"); put("description", desc) }
    private fun arrProp(desc: String) = buildJsonObject { put("type", "array"); put("description", desc) }
    private fun freeObjProp(desc: String) = buildJsonObject { put("type", "object"); put("description", desc) }
}
