package com.passvault.core.interchange

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.interchange.model.InterchangeFormat
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.InterchangeItemType
import com.passvault.core.interchange.model.InterchangeWarning
import com.passvault.core.interchange.model.Sensitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal expect fun exportDenied(message: String): Nothing

data class PlaintextExportAuthorization(val acknowledgedRisk: Boolean, val reauthenticated: Boolean)

class InterchangeExport(val bytes: ByteArray, val warnings: List<InterchangeWarning>) : Sensitive()

object InterchangeExporter {
    fun export(
        items: List<InterchangeItem>,
        format: InterchangeFormat,
        authorization: PlaintextExportAuthorization? = null,
        neutralizeFormulas: Boolean = true,
    ): ByteArray = exportWithWarnings(items, format, authorization, neutralizeFormulas).bytes

    fun preview(items: List<InterchangeItem>, format: InterchangeFormat): List<InterchangeWarning> =
        items.flatMapIndexed { ordinal, item ->
            when {
                !supports(format, item) -> listOf(InterchangeWarning(exclusionCode(format), ordinal = ordinal))
                else -> lossCodes(item, format).map { InterchangeWarning(it, ordinal = ordinal) }
            }
        }

    fun exportWithWarnings(
        items: List<InterchangeItem>,
        format: InterchangeFormat,
        authorization: PlaintextExportAuthorization? = null,
        neutralizeFormulas: Boolean = true,
    ): InterchangeExport {
        if (authorization?.acknowledgedRisk != true || !authorization.reauthenticated) {
            exportDenied("Plaintext export requires risk acknowledgement and reauthentication")
        }
        val supported = items.filter { supports(format, it) }
        val text = when (format) {
            InterchangeFormat.GENERIC_JSON -> Json.encodeToString(supported)
            InterchangeFormat.PASSVAULT_JSON -> buildJsonObject {
                put("format", "PassVaultInterchange")
                put("version", 1)
                put("items", JsonArray(supported.map { Json.encodeToJsonElement(InterchangeItem.serializer(), it) }))
            }.toString()
            InterchangeFormat.GENERIC_CSV -> exportCsv(supported, neutralizeFormulas)
            InterchangeFormat.BITWARDEN_CSV, InterchangeFormat.KEEPASS_CSV, InterchangeFormat.GOOGLE_CSV,
            InterchangeFormat.APPLE_CSV, InterchangeFormat.ONEPASSWORD_CSV ->
                vendorCsv(supported, format, neutralizeFormulas)
            InterchangeFormat.BITWARDEN_JSON -> exportBitwarden(supported).toString()
            InterchangeFormat.KEEPASS_XML -> exportKeePass(supported)
            InterchangeFormat.ONEPASSWORD_1PUX -> {
                return InterchangeExport(exportOnePassword(supported), preview(items, format))
            }
            else -> error("Use a format-specific encrypted export")
        }
        return InterchangeExport(text.encodeToByteArray(), preview(items, format))
    }

    suspend fun exportEncryptedCsv(
        items: List<InterchangeItem>,
        password: ByteArray,
        crypto: CryptoEngine,
        reauthenticated: Boolean,
    ): ByteArray {
        if (!reauthenticated) exportDenied("Encrypted export requires reauthentication")
        val plain = exportCsv(items, true).encodeToByteArray()
        return try {
            EncryptedCsv.seal(plain, password, crypto)
        } finally {
            crypto.secureWipe(plain)
        }
    }

    suspend fun exportKeePassKdbx(
        items: List<InterchangeItem>,
        password: ByteArray,
        crypto: CryptoEngine,
        reauthenticated: Boolean,
    ): InterchangeExport {
        if (!reauthenticated) exportDenied("Encrypted export requires reauthentication")
        val format = InterchangeFormat.KEEPASS_KDBX
        val plain = exportKeePass(items.filter { supports(format, it) }, database = true).encodeToByteArray()
        return try {
            InterchangeExport(sealKdbx(plain, password, crypto), preview(items, format))
        } finally {
            crypto.secureWipe(plain)
        }
    }
}

private fun supports(format: InterchangeFormat, item: InterchangeItem): Boolean = when (format) {
    InterchangeFormat.BITWARDEN_JSON -> bitwardenTypes.indexOf(item.type) > 0
    InterchangeFormat.BITWARDEN_CSV -> item.type in setOf(InterchangeItemType.Login, InterchangeItemType.SecureNote)
    InterchangeFormat.KEEPASS_CSV, InterchangeFormat.GOOGLE_CSV, InterchangeFormat.APPLE_CSV,
    InterchangeFormat.ONEPASSWORD_CSV -> item.type == InterchangeItemType.Login
    InterchangeFormat.ONEPASSWORD_1PUX -> categories.containsValue(item.type)
    InterchangeFormat.KEEPASS_XML, InterchangeFormat.KEEPASS_KDBX -> item.xmlSafe()
    else -> true
}

private fun exclusionCode(format: InterchangeFormat) = when (format) {
    InterchangeFormat.KEEPASS_XML, InterchangeFormat.KEEPASS_KDBX -> "ITEM_INVALID_XML_TEXT"
    else -> "ITEM_TYPE_EXCLUDED"
}

private fun InterchangeItem.xmlSafe() = (listOfNotNull(title, username, password, notes, folder, totp) +
    urls + customFields.flatMap { listOf(it.name, it.value) }).none { value ->
    value.any { it < ' ' && it !in "\t\r\n" || it == '\uFFFE' || it == '\uFFFF' }
}

private fun lossCodes(item: InterchangeItem, format: InterchangeFormat): List<String> = when (format) {
    InterchangeFormat.BITWARDEN_JSON -> bitwardenLosses(item)
    InterchangeFormat.ONEPASSWORD_1PUX -> onePasswordLosses(item)
    InterchangeFormat.KEEPASS_KDBX, InterchangeFormat.KEEPASS_XML -> buildList {
        if (item.type != InterchangeItemType.Login) add("TYPE_IN_PASSVAULT_EXTENSION")
        if (item.attachments.isNotEmpty()) add("ATTACHMENTS_IN_PASSVAULT_EXTENSION")
    }
    InterchangeFormat.BITWARDEN_CSV, InterchangeFormat.KEEPASS_CSV, InterchangeFormat.GOOGLE_CSV,
    InterchangeFormat.APPLE_CSV, InterchangeFormat.ONEPASSWORD_CSV -> csvLosses(item, format)
    else -> emptyList()
}

private fun bitwardenLosses(item: InterchangeItem): List<String> = buildList {
    if (item.type != InterchangeItemType.Login && item.hasLoginFields()) add("LOGIN_FIELDS_OMITTED")
    if (item.tags.isNotEmpty()) add("TAGS_OMITTED")
    if (item.attachments.isNotEmpty()) add("ATTACHMENTS_OMITTED")
    if (item.expiresAt != null || item.metadata.isNotEmpty() || item.sourceFolderId != null) add("METADATA_OMITTED")
}

private fun onePasswordLosses(item: InterchangeItem): List<String> = buildList {
    val document = item.documentAttachment()
    val supportedDocuments = if (document == null) 0 else 1
    if (item.attachments.size > supportedDocuments) add("ATTACHMENTS_OMITTED")
    if (document?.mediaType != null) add("ATTACHMENT_MEDIA_TYPE_OMITTED")
    if (item.folder != null || item.reprompt != null || item.vendorMetadata()) add("METADATA_OMITTED")
}

private fun csvLosses(item: InterchangeItem, format: InterchangeFormat): List<String> = buildList {
    val bitwarden = format == InterchangeFormat.BITWARDEN_CSV
    if (item.urls.size > 1 && !bitwarden) add("ADDITIONAL_URLS_OMITTED")
    if (item.customFields.isNotEmpty()) {
        add(if (bitwarden) "CUSTOM_FIELD_TYPES_OMITTED" else "CUSTOM_FIELDS_OMITTED")
    }
    if (item.totp != null && format == InterchangeFormat.GOOGLE_CSV) add("TOTP_OMITTED")
    if (item.folder != null && !csvSupportsFolders(format)) add("FOLDER_OMITTED")
    if (item.tags.isNotEmpty()) add("TAGS_OMITTED")
    if (item.attachments.isNotEmpty()) add("ATTACHMENTS_OMITTED")
    if (item.vendorMetadata() || item.csvFlagsOmitted(bitwarden)) add("METADATA_OMITTED")
}

private fun csvSupportsFolders(format: InterchangeFormat) =
    format in setOf(InterchangeFormat.BITWARDEN_CSV, InterchangeFormat.KEEPASS_CSV)

private fun InterchangeItem.csvFlagsOmitted(bitwarden: Boolean) = !bitwarden && (favorite || reprompt != null)

private fun InterchangeItem.vendorMetadata() = listOf(
    expiresAt != null, metadata.isNotEmpty(), card != null, identity != null,
    sourceItemId != null, sourceFolderId != null, uriMatch.isNotEmpty(),
).any { it }

private fun InterchangeItem.hasLoginFields() = username != null || password != null || totp != null || urls.isNotEmpty()

internal fun needsFormulaProtection(value: String): Boolean {
    val first = value.dropWhile { it <= ' ' }.firstOrNull()
    return first != null && first in "=+-@＝＋－＠" || value.firstOrNull() in listOf('\t', '\r', '\n')
}

private fun cell(value: String): String {
    return "\"" + value.replace("\"", "\"\"") + "\""
}

private fun exportCsv(items: List<InterchangeItem>, neutralize: Boolean) = buildString {
    append("title,type,url,username,password,notes,totp,folder,passvault_extra\r\n")
    for (item in items) {
        val record = Json.encodeToJsonElement(InterchangeItem.serializer(), item) as JsonObject
        val scalarKeys = setOf("title", "type", "urls", "username", "password", "notes", "totp", "folder")
        val cells = mapOf(
            "title" to item.title, "type" to item.type.name, "url" to item.urls.firstOrNull(),
            "username" to item.username, "password" to item.password, "notes" to item.notes,
            "totp" to item.totp, "folder" to item.folder,
        )
        val escaped = cells.filterValues { neutralize && it != null && needsFormulaProtection(it) }.keys
        val extra = buildJsonObject {
            record.filterKeys { it !in scalarKeys }.forEach { (key, value) -> put(key, value) }
            if (escaped.isNotEmpty()) put("escaped", JsonArray(escaped.map(::JsonPrimitive)))
            put("additionalUrls", JsonArray(item.urls.drop(1).map(::JsonPrimitive)))
            put("present", JsonArray(scalarKeys.filter(record::containsKey).map(::JsonPrimitive)))
        }
        val row = cells.map { (name, value) -> if (name in escaped) "'" + value else value.orEmpty() }
        append((row + extra.toString()).joinToString(",", transform = ::cell)).append("\r\n")
    }
}

private fun vendorCsv(items: List<InterchangeItem>, format: InterchangeFormat, neutralize: Boolean) = buildString {
    val headers = vendorHeaders(format)
    append(headers.joinToString(",")).append("\r\n")
    for (item in items) {
        val values = headers.map { header -> vendorValue(item, header.lowercase()).orEmpty() }
        append(values.joinToString(",") { cell(if (neutralize && needsFormulaProtection(it)) "'" + it else it) })
        append("\r\n")
    }
}

private fun vendorHeaders(format: InterchangeFormat) = when (format) {
    InterchangeFormat.BITWARDEN_CSV -> listOf("folder", "favorite", "type", "name", "notes", "fields",
        "reprompt", "login_uri", "login_username", "login_password", "login_totp")
    InterchangeFormat.KEEPASS_CSV -> listOf("Group", "Title", "Username", "Password", "URL", "Notes", "TOTP")
    InterchangeFormat.GOOGLE_CSV -> listOf("name", "url", "username", "password", "note")
    InterchangeFormat.APPLE_CSV -> listOf("Title", "URL", "Username", "Password", "Notes", "OTPAuth")
    InterchangeFormat.ONEPASSWORD_CSV -> listOf("Title", "Url", "Username", "Password", "Notes", "OTPAuth")
    else -> error("Unsupported CSV format")
}

private fun vendorValue(item: InterchangeItem, column: String): String? = when (column) {
    "title", "name" -> item.title
    "folder", "group" -> item.folder
    "url" -> item.urls.firstOrNull()
    "username", "login_username" -> item.username
    "password", "login_password" -> item.password
    "note", "notes" -> item.notes
    "totp", "otpauth", "login_totp" -> item.totp
    else -> bitwardenValue(item, column)
}

private fun bitwardenValue(item: InterchangeItem, column: String): String? = when (column) {
    "type" -> if (item.type == InterchangeItemType.SecureNote) "note" else "login"
    "favorite" -> if (item.favorite) "1" else "0"
    "fields" -> item.customFields.joinToString("\n") { it.name + ": " + it.value }
    "reprompt" -> item.reprompt?.toString() ?: "0"
    "login_uri" -> item.urls.joinToString("\n")
    else -> error("Unsupported CSV column")
}

private fun exportBitwarden(items: List<InterchangeItem>): JsonObject {
    val folders = items.mapNotNull { it.folder }.distinct().mapIndexed { i, name -> name to "folder-$i" }.toMap()
    return buildJsonObject {
        put("encrypted", false)
        put("folders", JsonArray(folders.map { (name, id) -> buildJsonObject { put("name", name); put("id", id) } }))
        put("items", JsonArray(items.map { item ->
            buildJsonObject {
                val type = bitwardenTypes.indexOf(item.type)
                require(type > 0)
                put("type", type)
                put("name", item.title)
                put("favorite", item.favorite)
                item.reprompt?.let { put("reprompt", it) }
                item.sourceItemId?.let { put("id", it) }
                item.notes?.let { put("notes", it) }
                item.folder?.let { put("folderId", folders.getValue(it)) }
                item.card?.let { put("card", it) }
                item.identity?.let { put("identity", it) }
                if (type == 2) put("secureNote", buildJsonObject { put("type", 0) })
                if (type == 1) put("login", buildJsonObject {
                    item.username?.let { put("username", it) }
                    item.password?.let { put("password", it) }
                    item.totp?.let { put("totp", it) }
                    put("uris", JsonArray(item.urls.mapIndexed { i, uri ->
                        buildJsonObject { put("uri", uri); put("match", JsonPrimitive(item.uriMatch.getOrNull(i))) }
                    }))
                })
                put("fields", JsonArray(item.customFields.map {
                    buildJsonObject {
                        put("name", it.name)
                        put("value", it.value)
                        put("type", if (it.hidden) 1 else 0)
                    }
                }))
            }
        }))
    }
}

private fun xml(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\r", "&#13;")

internal const val PORTABLE_FIELDS = "PassVault.Interchange.v1"
internal val portableKeys = setOf("type", "favorite", "card", "identity", "reprompt", "uriMatch",
    "metadata", "sourceItemId", "sourceFolderId", "folder", "tags", "expiresAt", "attachments")

private fun extension(item: InterchangeItem): String {
    val record = Json.encodeToJsonElement(InterchangeItem.serializer(), item) as JsonObject
    val fields = buildJsonObject {
        record.filterKeys { it in portableKeys }.forEach { (key, value) -> put(key, value) }
        put("folder", item.folder?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull)
        put("sourceItemId", item.sourceItemId?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull)
        if (item.customFields.any { it.name in standardKeys }) put("customFields", record.getValue("customFields"))
        if (item.urls.size > 1) put("additionalUrls", JsonArray(item.urls.drop(1).map(::JsonPrimitive)))
    }
    if (fields.isEmpty()) return ""
    return "<CustomData><Item><Key>" + PORTABLE_FIELDS + "</Key><Value>" + xml(fields.toString()) +
        "</Value></Item></CustomData>"
}

private fun exportKeePass(items: List<InterchangeItem>, database: Boolean = false) = buildString {
    append("<KeePassFile><Meta/><Root>")
    if (database) append("<Group><Name>PassVault</Name><UUID>AAAAAAAAAAAAAAAAAAAAAQ==</UUID>")
    items.groupBy { it.folder }.entries.forEachIndexed { groupIndex, (folder, entries) ->
        append("<Group><Name>").append(xml(folder.orEmpty())).append("</Name>")
        if (database) append("<UUID>").append(keePassId(0, groupIndex)).append("</UUID>")
        entries.forEachIndexed { index, item ->
            append("<Entry>")
            if (database) append("<UUID>").append(keePassId(groupIndex + 1, index)).append("</UUID>")
            fun field(name: String, value: String?, hidden: Boolean = false) {
                val protection = if (hidden) " ProtectInMemory=\"True\"" else ""
                if (value != null) append("<String><Key>").append(xml(name)).append("</Key><Value")
                    .append(protection).append(">")
                    .append(xml(value)).append("</Value></String>")
            }
            field("Title", item.title)
            field("UserName", item.username)
            field("Password", item.password)
            field("Notes", item.notes)
            field("URL", item.urls.firstOrNull())
            field("otp", item.totp)
            item.customFields.filter { it.name !in standardKeys }.forEach { field(it.name, it.value, it.hidden) }
            append(extension(item))
            append("</Entry>")
        }
        append("</Group>")
    }
    if (database) append("</Group>")
    append("</Root></KeePassFile>")
}

private fun keePassId(group: Int, entry: Int): String = kotlin.io.encoding.Base64.encode(
    okio.Buffer().writeInt(1).writeInt(group).writeInt(entry).writeInt(0).readByteArray(),
)
