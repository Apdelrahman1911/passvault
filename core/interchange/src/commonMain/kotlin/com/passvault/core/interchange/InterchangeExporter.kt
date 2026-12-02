package com.passvault.core.interchange

import com.passvault.core.interchange.model.InterchangeFormat
import com.passvault.core.interchange.model.InterchangeItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal expect fun exportDenied(message: String): Nothing

data class PlaintextExportAuthorization(val acknowledgedRisk: Boolean, val reauthenticated: Boolean)

object InterchangeExporter {
    fun export(
        items: List<InterchangeItem>,
        format: InterchangeFormat,
        authorization: PlaintextExportAuthorization? = null,
        neutralizeFormulas: Boolean = true,
    ): ByteArray {
        if (authorization?.acknowledgedRisk != true || !authorization.reauthenticated) {
            exportDenied("Plaintext export requires risk acknowledgement and reauthentication")
        }
        return when (format) {
            InterchangeFormat.GENERIC_JSON -> Json.encodeToString(items)
            InterchangeFormat.GENERIC_CSV -> exportCsv(items, neutralizeFormulas)
            InterchangeFormat.BITWARDEN_JSON -> exportBitwarden(items).toString()
            InterchangeFormat.KEEPASS_XML -> exportKeePass(items)
            else -> error("Unsupported export format")
        }.encodeToByteArray()
    }
}

private fun cell(value: String, neutralize: Boolean): String {
    val first = value.dropWhile { it <= ' ' }.firstOrNull()
    val dangerous = first != null && first in "=+-@＝＋－＠" || value.firstOrNull() in listOf('\t', '\r', '\n')
    val prefix = if (neutralize && dangerous) "'" else ""
    return "\"" + prefix + value.replace("\"", "\"\"") + "\""
}

private fun exportCsv(items: List<InterchangeItem>, neutralize: Boolean) = buildString {
    append("title,type,url,username,password,notes,totp,folder,passvault_extra\r\n")
    for (item in items) {
        val record = Json.encodeToJsonElement(InterchangeItem.serializer(), item) as JsonObject
        val scalarKeys = setOf("title", "type", "urls", "username", "password", "notes", "totp", "folder")
        val extra = buildJsonObject {
            record.filterKeys { it !in scalarKeys }.forEach { (key, value) -> put(key, value) }
            put("additionalUrls", JsonArray(item.urls.drop(1).map(::JsonPrimitive)))
            put("present", JsonArray(scalarKeys.filter(record::containsKey).map(::JsonPrimitive)))
        }
        val row = listOf(item.title, item.type.name, item.urls.firstOrNull(), item.username, item.password,
            item.notes, item.totp, item.folder, extra.toString())
        append(row.joinToString(",") { cell(it.orEmpty(), neutralize) }).append("\r\n")
    }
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
    "metadata", "sourceItemId", "sourceFolderId")

private fun extension(item: InterchangeItem): String {
    val record = Json.encodeToJsonElement(InterchangeItem.serializer(), item) as JsonObject
    val fields = buildJsonObject {
        record.filterKeys { it in portableKeys }.forEach { (key, value) -> put(key, value) }
        if (item.customFields.any { it.name in standardKeys }) put("customFields", record.getValue("customFields"))
        if (item.urls.size > 1) put("additionalUrls", JsonArray(item.urls.drop(1).map(::JsonPrimitive)))
    }
    if (fields.isEmpty()) return ""
    return "<CustomData><Item><Key>" + PORTABLE_FIELDS + "</Key><Value>" + xml(fields.toString()) +
        "</Value></Item></CustomData>"
}

private fun exportKeePass(items: List<InterchangeItem>) = buildString {
    append("<KeePassFile><Meta/><Root>")
    items.groupBy { it.folder }.forEach { (folder, entries) ->
        append("<Group><Name>").append(xml(folder.orEmpty())).append("</Name>")
        entries.forEach { item ->
            append("<Entry>")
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
    append("</Root></KeePassFile>")
}
