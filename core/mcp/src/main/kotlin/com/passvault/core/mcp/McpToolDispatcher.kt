package com.passvault.core.mcp

import com.passvault.core.crypto.PassphraseGenerator
import com.passvault.core.crypto.PasswordGenerationOptions
import com.passvault.core.database.item.VaultItemSummary
import com.passvault.core.domain.health.DEFAULT_STALE_PASSWORD_DAYS
import com.passvault.core.domain.health.analyzeVaultHealth
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.mcp.McpAuditRecord
import com.passvault.core.domain.mcp.McpScope
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.Folder
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.Tag
import com.passvault.core.domain.model.TagId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.util.UUID
import kotlin.time.Duration.Companion.days

/**
 * Dispatches authenticated MCP tool calls and resource reads against [HeadlessVaultRuntime].
 * Each call authorizes fresh against SQLite, unwraps an ephemeral VEK, executes, wipes VEK,
 * and appends a redacted entry to [McpAuditStore].
 */
internal class McpToolDispatcher(
    private val runtime: HeadlessVaultRuntime,
    private val tokenCharsProvider: () -> CharArray,
    private val dnsResolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
) {
    suspend fun callTool(name: String, args: JsonObject): JsonObject {
        val spec = requireNotNull(McpToolRegistry.findTool(name)) { "Unknown MCP tool: $name" }
        val tokenChars = tokenCharsProvider()
        val tokenId = parseTokenId(tokenChars)
        val vaultHandle = resolveTargetHandle(args.optString("vault"), tokenId)
        val requestedFolder = args.optString("folderId")
        val targetItemId = args.optString("itemId")
        return try {
            val payload = runtime.withVaultCall(
                tokenChars = tokenChars,
                vaultHandle = vaultHandle,
                requiredScope = spec.requiredScope,
                requiredAnyScopes = spec.requiredAnyScopes,
                requestedFolderId = requestedFolder,
            ) { ctx ->
                executeTool(name, args, ctx)
            }
            audit(tokenId, name, vaultHandle, targetItemId, "ok")
            payload
        } catch (auth: McpAuthException) {
            audit(tokenId, name, vaultHandle, targetItemId, "denied:${auth.code}")
            throw auth
        } catch (err: IllegalArgumentException) {
            audit(tokenId, name, vaultHandle, targetItemId, "invalid")
            throw err
        }
    }

    private fun parseTokenId(tokenChars: CharArray): String {
        val parsed = McpTokenCodec.parse(tokenChars) ?: throw McpAuthException.InvalidFormat()
        return parsed.use { it.tokenId }
    }

    suspend fun readResource(uri: String): JsonObject {
        val tokenChars = tokenCharsProvider()
        val parsed = McpTokenCodec.parse(tokenChars) ?: throw McpAuthException.InvalidFormat()
        val tokenId = parsed.use { it.tokenId }
        val vaultHandle = resolveTargetHandle(null, tokenId)
        val scope = when (uri) {
            "passvault://vault/status" -> null
            "passvault://vault/summary" -> McpScope.READ_METADATA
            "passvault://vault/health" -> McpScope.HEALTH_AUDIT
            else -> throw IllegalArgumentException("Unknown MCP resource: $uri")
        }
        return runtime.withVaultCall(tokenChars, vaultHandle, scope) { ctx ->
            when (uri) {
                "passvault://vault/status" -> buildVaultInfo(ctx)
                "passvault://vault/summary" -> buildVaultSummary(ctx)
                else -> runHealthAudit(ctx, DEFAULT_STALE_PASSWORD_DAYS)
            }
        }
    }

    private suspend fun resolveTargetHandle(requested: String?, tokenId: String): String {
        val discovered = runtime.discoverHandlesForToken(tokenId)
        val selected = requested?.takeIf { it.isNotBlank() } ?: discovered.firstOrNull()
        return selected ?: throw McpAuthException.UnknownToken()
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun executeTool(name: String, args: JsonObject, ctx: McpVaultCallContext): JsonObject =
        when (name) {
            "vault_info" -> buildVaultInfo(ctx)
            "vault_list" -> buildJsonObject {
                put("vaults", JsonArray(ctx.policy.vaultHandles.map(::JsonPrimitive)))
            }
            "item_list" -> McpItemHandlers.listItems(ctx, args)
            "item_search" -> McpItemHandlers.searchItems(ctx, args)
            "item_get_metadata" -> McpItemHandlers.getMetadata(ctx, args)
            "item_get" -> McpItemHandlers.getItem(ctx, args)
            "item_create" -> McpItemHandlers.createItem(ctx, args)
            "item_update" -> McpItemHandlers.updateItem(ctx, args)
            "item_trash" -> McpLifecycleHandlers.trashItem(ctx, args)
            "item_restore" -> McpLifecycleHandlers.restoreItem(ctx, args)
            "item_delete_permanent" -> McpLifecycleHandlers.deletePermanent(ctx, args)
            "item_revisions" -> McpLifecycleHandlers.listRevisions(ctx, args)
            "item_restore_revision" -> McpLifecycleHandlers.restoreRevision(ctx, args)
            "item_duplicate" -> McpItemHandlers.duplicateItem(ctx, args)
            "totp_generate" -> McpItemHandlers.generateTotp(ctx, args)
            "attachment_list" -> McpAttachmentHandlers.listAttachments(ctx, args)
            "attachment_upload" -> McpAttachmentHandlers.uploadAttachment(ctx, args)
            "attachment_download" -> McpAttachmentHandlers.downloadAttachment(ctx, args)
            "attachment_delete" -> McpAttachmentHandlers.deleteAttachment(ctx, args)
            "secret_run_command" -> runSecretCommand(ctx, args)
            "secret_render_file" -> renderSecretFile(ctx, args)
            "secret_http_request" -> executeSecretHttp(ctx, args)
            "folder_list" -> McpOrgHandlers.listFolders(ctx)
            "folder_save" -> McpOrgHandlers.saveFolder(ctx, args)
            "folder_delete" -> McpOrgHandlers.deleteFolder(ctx, args)
            "tag_list" -> McpOrgHandlers.listTags(ctx)
            "tag_save" -> McpOrgHandlers.saveTag(ctx, args)
            "tag_delete" -> McpOrgHandlers.deleteTag(ctx, args)
            "trash_list" -> McpLifecycleHandlers.listTrash(ctx, args)
            "trash_empty" -> McpLifecycleHandlers.emptyTrash(ctx)
            "generate_secret" -> McpOrgHandlers.generateSecret(ctx, args)
            "health_audit" -> runHealthAudit(
                ctx,
                args["staleAfterDays"]?.jsonPrimitive?.intOrNull ?: DEFAULT_STALE_PASSWORD_DAYS,
            )
            else -> throw IllegalArgumentException("Unknown MCP tool: $name")
        }

    private suspend fun runSecretCommand(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val cmd = args["command"]?.jsonArray?.map { it.jsonPrimitive.content }
            ?: throw IllegalArgumentException("Missing required field: command")
        val envObj = args["env"]?.jsonObject
            ?: throw IllegalArgumentException("Missing required field: env")
        val envMap = envObj.entries.associate { (k, v) -> k to v.jsonPrimitive.content }
        val timeout = args["timeoutSeconds"]?.jsonPrimitive?.longOrNull ?: DEFAULT_CMD_TIMEOUT_SECONDS
        val maxBytes = args["maxOutputBytes"]?.jsonPrimitive?.intOrNull ?: DEFAULT_MAX_OUTPUT_BYTES
        return McpSecretUsageHelpers.runCommand(ctx, cmd, envMap, timeout, maxBytes)
    }

    private suspend fun renderSecretFile(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val template = args.reqString("template")
        val outputPath = args.reqString("outputPath")
        val overwrite = args["overwrite"]?.jsonPrimitive?.booleanOrNull ?: false
        return McpSecretUsageHelpers.renderFile(ctx, template, outputPath, overwrite)
    }

    private suspend fun executeSecretHttp(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val method = args.reqString("method")
        val url = args.reqString("url")
        val headers = args["headers"]?.jsonObject?.entries
            ?.associate { (k, v) -> k to v.jsonPrimitive.content }
            .orEmpty()
        val body = args.optString("body")
        val timeout = args["timeoutSeconds"]?.jsonPrimitive?.longOrNull ?: DEFAULT_HTTP_TIMEOUT_SECONDS
        val maxBytes = args["maxResponseBytes"]?.jsonPrimitive?.intOrNull ?: DEFAULT_MAX_OUTPUT_BYTES
        val follow = args["followRedirects"]?.jsonPrimitive?.booleanOrNull ?: false
        return McpSecretUsageHelpers.httpRequest(
            ctx, method, url, headers, body, timeout, maxBytes, follow, dnsResolver,
        )
    }

    private fun buildVaultInfo(ctx: McpVaultCallContext): JsonObject = buildJsonObject {
        put("activeVault", ctx.handle)
        put("tokenId", ctx.tokenId)
        put("preset", ctx.policy.preset.name)
        put("scopes", JsonArray(ctx.policy.scopes.map { JsonPrimitive(it.name) }))
        put("vaultHandles", JsonArray(ctx.policy.vaultHandles.map(::JsonPrimitive)))
        ctx.policy.folderId?.let { put("folderScope", it) }
    }

    private suspend fun buildVaultSummary(ctx: McpVaultCallContext): JsonObject {
        val activeCount = if (ctx.policy.folderId == null) {
            ctx.items.countActive()
        } else {
            McpItemHandlers.collectAllSummaries(ctx, trash = false).size
        }
        val trashCount = if (ctx.policy.folderId == null) {
            ctx.items.countTrash()
        } else {
            McpItemHandlers.collectAllSummaries(ctx, trash = true).size
        }
        val folders = ctx.folders.getAll().getOrThrow().filter {
            ctx.policy.folderId == null || it.id.value == ctx.policy.folderId
        }
        val tags = ctx.tags.getAll().getOrThrow()
        return buildJsonObject {
            put("vault", ctx.handle)
            put("activeItems", activeCount)
            put("trashedItems", trashCount)
            put("folders", folders.size)
            put("tags", tags.size)
        }
    }

    private suspend fun runHealthAudit(ctx: McpVaultCallContext, staleAfterDays: Int): JsonObject {
        val inputs = ctx.credentials.getCredentialsForHealthAnalysis().getOrThrow()
        return try {
            val scoped = if (ctx.policy.folderId == null) {
                inputs
            } else {
                inputs.filter { it.folderId?.value == ctx.policy.folderId }
            }
            val report = analyzeVaultHealth(scoped, ctx.clock.now(), staleAfterDays = staleAfterDays)
            buildJsonObject {
                put("vault", ctx.handle)
                put("overallScore", report.overallScore)
                put("totalAnalyzed", report.totalAnalyzed)
                put("weakCount", report.weakPasswords.size)
                put("duplicateGroupCount", report.duplicatePasswords.size)
                put("oldCount", report.oldPasswords.size)
                put(
                    "actions",
                    buildJsonArray {
                        report.actionItems.forEach { item ->
                            add(
                                buildJsonObject {
                                    put("itemId", item.credential.value)
                                    put("action", item.action.name)
                                    put("penalty", item.action.penalty)
                                },
                            )
                        }
                    },
                )
            }
        } finally {
            inputs.forEach { input ->
                input.password?.clear()
                input.username?.clear()
                input.email?.clear()
            }
        }
    }

    private suspend fun audit(
        tokenId: String,
        tool: String,
        vaultHandle: String,
        itemId: String?,
        outcome: String,
    ) {
        runCatching {
            runtime.auditStore.append(
                McpAuditRecord(
                    timestampMillis = runtime.clock.now().toEpochMilliseconds(),
                    tokenId = tokenId,
                    tool = tool,
                    vaultHandle = vaultHandle,
                    itemId = itemId,
                    outcome = outcome,
                ),
            )
        }
    }

    private companion object {
        const val DEFAULT_CMD_TIMEOUT_SECONDS = 30L
        const val DEFAULT_HTTP_TIMEOUT_SECONDS = 15L
        const val DEFAULT_MAX_OUTPUT_BYTES = 65_536
    }
}

internal object McpItemHandlers {
    private const val MAX_PAGE_LIMIT = 100
    private const val SUMMARY_PAGE_LIMIT = 32
    private const val DEFAULT_PAGE_LIMIT = 50

    private data class ListFilter(
        val cursor: String,
        val type: VaultItemType?,
        val folderId: String?,
        val tagId: String?,
        val favoriteOnly: Boolean,
    )

    suspend fun listItems(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val filter = ListFilter(
            cursor = args.optString("cursor").orEmpty(),
            type = args.optString("type")?.uppercase()?.let(VaultItemType::valueOf),
            folderId = ctx.policy.folderId ?: args.optString("folderId"),
            tagId = args.optString("tagId"),
            favoriteOnly = args["favoriteOnly"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
        val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: DEFAULT_PAGE_LIMIT).coerceIn(1, MAX_PAGE_LIMIT)
        val matched = collectAllSummaries(ctx, trash = false).filter { matchesListFilter(it, filter) }
        val page = matched.take(limit)
        val nextCursor = if (matched.size > limit) page.last().id.value else null
        return buildJsonObject {
            put("items", buildJsonArray { page.forEach { add(McpItemCodec.summaryToJson(it)) } })
            nextCursor?.let { put("nextCursor", it) }
        }
    }

    private fun matchesListFilter(summary: VaultItemSummary, filter: ListFilter): Boolean {
        val cursorOk = filter.cursor.isEmpty() || summary.id.value > filter.cursor
        val typeOk = filter.type == null || summary.type == filter.type
        val folderOk = filter.folderId == null || summary.folder?.value == filter.folderId
        val tagOk = filter.tagId == null || summary.tags.any { it.value == filter.tagId }
        val favOk = !filter.favoriteOnly || summary.favorite
        return listOf(cursorOk, typeOk, folderOk, tagOk, favOk).all { it }
    }

    suspend fun searchItems(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val query = args.reqString("query").lowercase()
        val typeFilter = args.optString("type")?.uppercase()?.let(VaultItemType::valueOf)
        val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: DEFAULT_PAGE_LIMIT).coerceIn(1, MAX_PAGE_LIMIT)
        val matches = collectAllSummaries(ctx, trash = false)
            .filter { summary ->
                (typeFilter == null || summary.type == typeFilter) &&
                    (summary.title.lowercase().contains(query) || summary.type.name.lowercase().contains(query))
            }
            .take(limit)
        return buildJsonObject {
            put("items", buildJsonArray { matches.forEach { add(McpItemCodec.summaryToJson(it)) } })
        }
    }

    suspend fun getMetadata(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val id = CredentialId(args.reqString("itemId"))
        val item = ctx.items.get(id) ?: throw IllegalArgumentException("Item not found: ${id.value}")
        return try {
            enforceFolderScope(ctx, item)
            val attachments = ctx.items.listAttachments(id)
            buildJsonObject {
                put("id", item.id.value)
                put("revision", item.revision)
                put("type", item.body.type.name)
                put("title", item.title.toStringUnsafe())
                item.folder?.let { put("folderId", it.value) }
                put("tags", JsonArray(item.tags.map { JsonPrimitive(it.value) }))
                put("favorite", item.favorite)
                put("hasTotp", (item.body as? ItemPayload.Login)?.otp != null)
                put("customFieldNames", JsonArray(item.fields.map { JsonPrimitive(it.name) }))
                put("attachmentCount", attachments.size)
                put("createdAt", item.createdAt)
                put("updatedAt", item.updatedAt)
                item.expiresAt?.let { put("expiresAt", it) }
            }
        } finally {
            item.clearSensitiveValues()
        }
    }

    suspend fun getItem(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val id = CredentialId(args.reqString("itemId"))
        val includeRevisions = args["includeRevisions"]?.jsonPrimitive?.booleanOrNull ?: false
        val item = ctx.items.get(id) ?: throw IllegalArgumentException("Item not found: ${id.value}")
        return try {
            enforceFolderScope(ctx, item)
            val attachments = ctx.items.listAttachments(id)
            val revisions = if (includeRevisions) ctx.items.revisions(id) else null
            McpItemCodec.detailToJson(item, attachments, revisions)
        } finally {
            item.clearSensitiveValues()
        }
    }

    suspend fun createItem(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val draft = McpItemCodec.buildNewItem(args, ctx.totp, ctx.policy.folderId)
        val created = try {
            validateFolderAndTagsExist(ctx, draft.folder?.value, draft.tags.map { it.value })
            ctx.items.create(draft)
        } finally {
            draft.clearSensitiveValues()
        }
        return try {
            buildJsonObject {
                put("id", created.id.value)
                put("revision", created.revision)
                put("type", created.body.type.name)
                put("createdAt", created.createdAt)
            }
        } finally {
            created.clearSensitiveValues()
        }
    }

    suspend fun updateItem(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val id = CredentialId(args.reqString("itemId"))
        val existing = ctx.items.get(id) ?: throw IllegalArgumentException("Item not found: ${id.value}")
        val updated = try {
            enforceFolderScope(ctx, existing)
            val expectedRev = args.optString("expectedRevision")
            if (expectedRev != null && expectedRev != existing.revision) {
                throw IllegalArgumentException("Revision conflict: expected $expectedRev")
            }
            val next = McpItemCodec.buildUpdatedItem(existing, args, ctx.totp, ctx.policy.folderId)
            try {
                validateFolderAndTagsExist(ctx, next.folder?.value, next.tags.map { it.value })
                ctx.items.update(next)
            } finally {
                next.clearSensitiveValues()
            }
        } finally {
            existing.clearSensitiveValues()
        }
        return try {
            buildJsonObject {
                put("id", updated.id.value)
                put("revision", updated.revision)
                put("updatedAt", updated.updatedAt)
            }
        } finally {
            updated.clearSensitiveValues()
        }
    }

    private suspend fun validateFolderAndTagsExist(
        ctx: McpVaultCallContext,
        folderId: String?,
        tagIds: List<String>,
    ) {
        if (folderId != null) {
            val folders = ctx.folders.getAll().getOrThrow().mapTo(HashSet()) { it.id.value }
            require(folderId in folders) { "Unknown folderId: $folderId" }
        }
        if (tagIds.isNotEmpty()) {
            val tags = ctx.tags.getAll().getOrThrow().mapTo(HashSet()) { it.id.value }
            val missing = tagIds.filterNot { it in tags }
            require(missing.isEmpty()) { "Unknown tagId(s): ${missing.joinToString(", ")}" }
        }
    }

    suspend fun duplicateItem(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val id = CredentialId(args.reqString("itemId"))
        val existing = ctx.items.get(id) ?: throw IllegalArgumentException("Item not found: ${id.value}")
        try {
            enforceFolderScope(ctx, existing)
        } finally {
            existing.clearSensitiveValues()
        }
        val copy = ctx.items.duplicateItem(id)
        return try {
            buildJsonObject { put("id", copy.id.value); put("revision", copy.revision) }
        } finally {
            copy.clearSensitiveValues()
        }
    }

    suspend fun generateTotp(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val id = CredentialId(args.reqString("itemId"))
        val item = requireNotNull(ctx.items.get(id)) { "Item not found: ${id.value}" }
        return try {
            enforceFolderScope(ctx, item)
            val login = requireNotNull(item.body as? ItemPayload.Login) { "Item is not a LOGIN item" }
            val otp = requireNotNull(login.otp) { "Item has no TOTP configured" }
            val now = ctx.clock.now()
            val code = ctx.totp.generate(otp, now).getOrThrow()
            val remaining = (code.expiresAt.epochSeconds - now.epochSeconds).coerceAtLeast(0L)
            buildJsonObject {
                put("itemId", id.value)
                put("code", code.value)
                put("remainingSeconds", remaining)
                put("periodSeconds", otp.periodSeconds)
            }
        } finally {
            item.clearSensitiveValues()
        }
    }

    suspend fun collectAllSummaries(ctx: McpVaultCallContext, trash: Boolean): List<VaultItemSummary> {
        val results = mutableListOf<VaultItemSummary>()
        var cursor = ""
        do {
            val page = if (trash) {
                ctx.items.listTrashSummariesPage(after = cursor, limit = SUMMARY_PAGE_LIMIT)
            } else {
                ctx.items.listSummariesPage(after = cursor, limit = SUMMARY_PAGE_LIMIT)
            }
            for (summary in page.items) {
                if (ctx.policy.folderId == null || summary.folder?.value == ctx.policy.folderId) {
                    results.add(summary)
                }
            }
            cursor = page.nextCursor ?: break
        } while (true)
        return results
    }

    internal fun enforceFolderScope(ctx: McpVaultCallContext, item: VaultItem) {
        if (ctx.policy.folderId != null && item.folder?.value != ctx.policy.folderId) {
            throw McpAuthException.FolderOutOfScope()
        }
    }
}

private object McpLifecycleHandlers {
    private const val DEFAULT_PAGE_LIMIT = 50
    private const val MAX_PAGE_LIMIT = 200
    private const val DEFAULT_RETENTION_DAYS = 30
    private const val MAX_RETENTION_DAYS = 90

    suspend fun trashItem(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val id = CredentialId(args.reqString("itemId"))
        val existing = ctx.items.get(id) ?: throw IllegalArgumentException("Item not found: ${id.value}")
        try {
            McpItemHandlers.enforceFolderScope(ctx, existing)
        } finally {
            existing.clearSensitiveValues()
        }
        val days = (args["retentionDays"]?.jsonPrimitive?.intOrNull ?: DEFAULT_RETENTION_DAYS)
            .coerceIn(1, MAX_RETENTION_DAYS)
        val purgeAt = (ctx.clock.now() + days.days).toEpochMilliseconds()
        val trashed = ctx.items.moveToTrash(id, purgeAt)
        return try {
            buildJsonObject {
                put("id", trashed.id.value)
                put("deletedAt", trashed.deletedAt)
                put("trashPurgeAt", trashed.trashPurgeAt)
            }
        } finally {
            trashed.clearSensitiveValues()
        }
    }

    suspend fun restoreItem(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val id = CredentialId(args.reqString("itemId"))
        enforceTrashedFolderScope(ctx, id)
        val restored = ctx.items.restoreFromTrash(id)
        return try {
            buildJsonObject {
                put("id", restored.id.value)
                put("revision", restored.revision)
            }
        } finally {
            restored.clearSensitiveValues()
        }
    }

    suspend fun deletePermanent(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val id = CredentialId(args.reqString("itemId"))
        enforceTrashedFolderScope(ctx, id)
        ctx.items.permanentlyDelete(id)
        return buildJsonObject { put("id", id.value); put("deleted", true) }
    }

    suspend fun listRevisions(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val id = CredentialId(args.reqString("itemId"))
        val existing = ctx.items.get(id) ?: throw IllegalArgumentException("Item not found: ${id.value}")
        try {
            McpItemHandlers.enforceFolderScope(ctx, existing)
        } finally {
            existing.clearSensitiveValues()
        }
        val revisions = ctx.items.revisions(id)
        return buildJsonObject {
            put("id", id.value)
            put("revisions", JsonArray(revisions.map(::JsonPrimitive)))
        }
    }

    suspend fun restoreRevision(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        if (ctx.policy.folderId != null) throw McpAuthException.FolderOutOfScope()
        val id = CredentialId(args.reqString("itemId"))
        val revision = args.reqString("revision")
        val existing = ctx.items.get(id) ?: throw IllegalArgumentException("Item not found: ${id.value}")
        try {
            McpItemHandlers.enforceFolderScope(ctx, existing)
        } finally {
            existing.clearSensitiveValues()
        }
        val restored = ctx.items.restoreRevision(id, revision)
        return try {
            buildJsonObject { put("id", restored.id.value); put("revision", restored.revision) }
        } finally {
            restored.clearSensitiveValues()
        }
    }

    suspend fun listTrash(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: DEFAULT_PAGE_LIMIT).coerceIn(1, MAX_PAGE_LIMIT)
        val cursor = args.optString("cursor").orEmpty()
        val matched = McpItemHandlers.collectAllSummaries(ctx, trash = true)
            .filter { cursor.isEmpty() || it.id.value > cursor }
        val page = matched.take(limit)
        val nextCursor = if (matched.size > limit) page.last().id.value else null
        return buildJsonObject {
            put("items", buildJsonArray { page.forEach { add(McpItemCodec.summaryToJson(it)) } })
            nextCursor?.let { put("nextCursor", it) }
        }
    }

    suspend fun emptyTrash(ctx: McpVaultCallContext): JsonObject {
        if (ctx.policy.folderId != null) throw McpAuthException.FolderOutOfScope()
        val removed = ctx.items.emptyTrash()
        return buildJsonObject { put("removedCount", removed) }
    }

    private suspend fun enforceTrashedFolderScope(ctx: McpVaultCallContext, id: CredentialId) {
        val requiredFolder = ctx.policy.folderId ?: return
        val match = McpItemHandlers.collectAllSummaries(ctx, trash = true).firstOrNull { it.id == id }
        if (match == null || match.folder?.value != requiredFolder) {
            throw McpAuthException.FolderOutOfScope()
        }
    }
}

internal object McpOrgHandlers {
    suspend fun listFolders(ctx: McpVaultCallContext): JsonObject {
        val folders = ctx.folders.getAll().getOrThrow().filter {
            ctx.policy.folderId == null || it.id.value == ctx.policy.folderId
        }
        return buildJsonObject {
            put(
                "folders",
                buildJsonArray {
                    folders.forEach { folder ->
                        add(
                            buildJsonObject {
                                put("id", folder.id.value)
                                folder.parentId?.let { put("parentId", it.value) }
                                put("name", folder.name)
                                folder.icon?.let { put("icon", it) }
                                put("sortOrder", folder.sortOrder)
                            },
                        )
                    }
                },
            )
        }
    }

    suspend fun saveFolder(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        if (ctx.policy.folderId != null) throw McpAuthException.FolderOutOfScope()
        val id = FolderId(args.optString("folderId") ?: UUID.randomUUID().toString())
        val folder = Folder(
            id = id,
            parentId = args.optString("parentId")?.let(::FolderId),
            name = args.reqString("name"),
            icon = args.optString("icon"),
            sortOrder = args["sortOrder"]?.jsonPrimitive?.intOrNull ?: 0,
            createdAt = ctx.clock.now(),
        )
        ctx.folders.save(folder).getOrThrow()
        return buildJsonObject { put("id", id.value); put("name", folder.name) }
    }

    suspend fun deleteFolder(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        if (ctx.policy.folderId != null) throw McpAuthException.FolderOutOfScope()
        val id = FolderId(args.reqString("folderId"))
        ctx.folders.delete(id).getOrThrow()
        return buildJsonObject { put("id", id.value); put("deleted", true) }
    }

    suspend fun listTags(ctx: McpVaultCallContext): JsonObject {
        val tags = ctx.tags.getAll().getOrThrow()
        return buildJsonObject {
            put(
                "tags",
                buildJsonArray {
                    tags.forEach { tag ->
                        add(
                            buildJsonObject {
                                put("id", tag.id.value)
                                put("name", tag.name)
                                tag.color?.let { put("color", it) }
                            },
                        )
                    }
                },
            )
        }
    }

    suspend fun saveTag(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        if (ctx.policy.folderId != null) throw McpAuthException.FolderOutOfScope()
        val id = TagId(args.optString("tagId") ?: UUID.randomUUID().toString())
        val tag = Tag(id = id, name = args.reqString("name"), color = args.optString("color"))
        ctx.tags.save(tag).getOrThrow()
        return buildJsonObject { put("id", id.value); put("name", tag.name) }
    }

    suspend fun deleteTag(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        if (ctx.policy.folderId != null) throw McpAuthException.FolderOutOfScope()
        val id = TagId(args.reqString("tagId"))
        ctx.tags.delete(id).getOrThrow()
        return buildJsonObject { put("id", id.value); put("deleted", true) }
    }

    suspend fun generateSecret(ctx: McpVaultCallContext, args: JsonObject): JsonObject =
        when (val mode = (args.optString("mode") ?: "password").lowercase()) {
            "password" -> {
                val options = PasswordGenerationOptions(
                    length = args["length"]?.jsonPrimitive?.intOrNull ?: DEFAULT_PASSWORD_LEN,
                    includeUppercase = args["includeUppercase"]?.jsonPrimitive?.booleanOrNull ?: true,
                    includeLowercase = args["includeLowercase"]?.jsonPrimitive?.booleanOrNull ?: true,
                    includeNumbers = args["includeNumbers"]?.jsonPrimitive?.booleanOrNull ?: true,
                    includeSymbols = args["includeSymbols"]?.jsonPrimitive?.booleanOrNull ?: true,
                    excludeAmbiguous = args["excludeAmbiguous"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
                val value = ctx.passwordGenerator.generate(options).getOrThrow()
                buildJsonObject { put("mode", mode); put("value", value) }
            }
            "passphrase" -> {
                val words = args["wordCount"]?.jsonPrimitive?.intOrNull ?: PassphraseGenerator.DEFAULT_WORD_COUNT
                val sep = args.optString("separator") ?: PassphraseGenerator.DEFAULT_SEPARATOR
                val chars = ctx.passphraseGenerator.generate(words, sep).getOrThrow()
                val value = try {
                    chars.concatToString()
                } finally {
                    chars.fill('\u0000')
                }
                buildJsonObject {
                    put("mode", mode)
                    put("value", value)
                    put("entropyBits", PassphraseGenerator.entropyBits(words))
                }
            }
            "username" -> generateUsername(ctx, args)
            else -> throw IllegalArgumentException("Unsupported generate_secret mode: $mode")
        }

    private suspend fun generateUsername(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val subMode = (args.optString("usernameMode") ?: "alphanumeric").lowercase()
        val value = when (subMode) {
            "alphanumeric" -> ctx.usernameGenerator.alphanumeric(
                args["length"]?.jsonPrimitive?.intOrNull ?: DEFAULT_USERNAME_LEN,
            )
            "pronounceable" -> ctx.usernameGenerator.pronounceable()
            "plus_address" -> ctx.usernameGenerator.plusAddress(
                args.reqString("user"),
                args.reqString("site"),
                args.reqString("domain"),
            )
            "catch_all" -> ctx.usernameGenerator.catchAll(args.reqString("site"), args.reqString("domain"))
            "alias" -> ctx.usernameGenerator.alias(
                args.reqString("pattern"),
                args.optString("user").orEmpty(),
                args.reqString("site"),
                args.reqString("domain"),
            )
            else -> throw IllegalArgumentException("Unsupported usernameMode: $subMode")
        }
        return buildJsonObject { put("mode", "username"); put("usernameMode", subMode); put("value", value) }
    }

    private const val DEFAULT_PASSWORD_LEN = 24
    private const val DEFAULT_USERNAME_LEN = 12
}

private fun JsonObject.reqString(key: String): String =
    this[key]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
        ?: throw IllegalArgumentException("Missing required field: $key")

private fun JsonObject.optString(key: String): String? =
    this[key]?.let { el ->
        if (el is JsonPrimitive && !el.isString && el.content == "null") null else el.jsonPrimitive.content
    }
