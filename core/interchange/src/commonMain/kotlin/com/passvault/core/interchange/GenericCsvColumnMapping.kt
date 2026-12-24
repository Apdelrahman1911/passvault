package com.passvault.core.interchange

import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeAttachment
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.InterchangeWarning
import com.passvault.core.interchange.model.InterchangeItemType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class GenericCsvColumnMapping(val columns: Map<String, Int> = emptyMap(), val delimiter: Char = ',') {
    init {
        require(delimiter in listOf(',', ';', '\t'))
        require(columns.values.distinct().size == columns.size)
    }
}

typealias CsvFieldMapping = GenericCsvColumnMapping

private class CsvCursor(val input: String, val delimiter: Char) {
    var index = if (input.startsWith('\uFEFF')) 1 else 0
    val current: Char? get() = input.getOrNull(index)

    fun field(): String {
        if (current != '"') {
            val start = index
            while (current != null && current !in listOf(delimiter, '\r', '\n')) {
                require(current != '"' && index - start < 1_048_576)
                index++
            }
            return input.substring(start, index)
        }
        index++
        val value = StringBuilder()
        while (true) {
            val c = requireNotNull(current)
            index++
            if (c == '"') {
                if (current != '"') break
                index++
            }
            require(value.length < 1_048_576)
            value.append(c)
        }
        return value.toString()
    }

    fun row(): List<String> = buildList {
        do {
            require(size < 256)
            add(field())
            val more = current == delimiter
            if (more) index++
        } while (more)
        require(current in listOf(null, '\r', '\n'))
        if (current == '\r') index++
        if (current == '\n') index++
    }
}

internal fun csvRows(input: String, delimiter: Char): Sequence<List<String>> = sequence {
    val cursor = CsvCursor(input, delimiter)
    var count = 0
    while (cursor.current != null) {
        require(++count <= 100_001)
        yield(cursor.row())
    }
}

internal fun csvImport(input: String, mapping: GenericCsvColumnMapping): ImportPlan {
    val rows = csvRows(input, mapping.delimiter).iterator()
    require(rows.hasNext())
    val labels = rows.next()
    val header = labels.map(String::lowercase)
    val normalizedMapping = mapping.columns.entries.associate { (k, v) -> k.lowercase() to v }
    require(normalizedMapping.values.all { it in header.indices })
    var extras = 0
    val items = mutableListOf<InterchangeItem>()
    for (row in rows) {
        if (row.size == 1 && row[0].isEmpty() && header.size > 1) continue
        val (item, extraCount) = parseCsvRow(row, labels, header, normalizedMapping)
        extras += extraCount
        items.add(item)
    }
    val warnings = if (extras == 0) emptyList() else listOf(InterchangeWarning("EXTRA_COLUMNS_PRESERVED", extras))
    return ImportPlan(items, warnings = warnings)
}

private fun parseCsvRow(
    row: List<String>,
    labels: List<String>,
    header: List<String>,
    normalizedMapping: Map<String, Int>,
): Pair<InterchangeItem, Int> {
    require(row.size == header.size)
    val used = mutableSetOf<Int>()
    fun field(vararg names: String): String? {
        val index = names.firstNotNullOfOrNull { normalizedMapping[it.lowercase()] }
            ?: names.firstNotNullOfOrNull { name ->
                header.indexOf(name.lowercase())
                    .takeIf { it >= 0 && it !in normalizedMapping.values && it !in used }
            }
        return index?.let { used.add(it); row[it] }
    }
    val record = field("passvault_extra")
    val item = if (record != null) {
        decodeCsvRecord(record) { key -> field(key) }
    } else {
        mappedItem(field("type"), ::field)
    }
    val custom = if (record == null) labels.indices.filter { it !in used }.map { index ->
        InterchangeCustomField(labels[index], row[index], hidden = true)
    } else emptyList()
    val merged = if (custom.isEmpty()) item else item.copy(customFields = item.customFields + custom)
    return merged to custom.size
}

private fun mappedItem(type: String?, lookup: (Array<out String>) -> String?): InterchangeItem {
    fun field(vararg names: String) = lookup(names)
    val urls = field("url", "website", "login_uri").orEmpty().lines().filter(String::isNotEmpty)
    val rawTitle = field("title", "name")
        ?: urls.firstOrNull()?.substringAfter("://")?.substringBefore('/')?.takeIf(String::isNotBlank)
    return InterchangeItem(
        title = requireNotNull(rawTitle),
        type = InterchangeItemType.entries.find { it.name.equals(type, true) }
            ?: if (type.equals("note", ignoreCase = true)) {
                InterchangeItemType.SecureNote
            } else {
                InterchangeItemType.Login
            },
        username = field("username", "login_username"),
        password = field("password", "login_password"),
        urls = urls,
        notes = field("notes", "note"),
        totp = field("totp", "otpauth", "login_totp", "one-time password")?.takeIf(String::isNotEmpty),
        folder = field("folder", "folderPath", "group")?.takeIf(String::isNotEmpty),
        favorite = field("favorite")?.lowercase() in setOf("1", "true"),
        reprompt = field("reprompt")?.toIntOrNull(),
        tags = field("tags").orEmpty().split(',').map(String::trim).filter(String::isNotEmpty),
        expiresAt = field("expiresAt", "expiresat", "expires_at")?.takeIf(String::isNotBlank)?.toLong(),
        attachments = field("attachments")?.takeIf(String::isNotBlank)?.let {
            Json.decodeFromJsonElement<List<InterchangeAttachment>>(boundedJson(it))
        }.orEmpty(),
        customFields = field("customFields")?.takeIf(String::isNotBlank)?.let {
            Json.decodeFromJsonElement<List<InterchangeCustomField>>(boundedJson(it))
        } ?: field("fields").orEmpty().lines().filter(String::isNotEmpty).map {
            InterchangeCustomField(it.substringBefore(':'), it.substringAfter(':', "").removePrefix(" "))
        },
    )
}

private fun decodeCsvRecord(record: String, field: (String) -> String?): InterchangeItem {
    val extra = boundedJson(record) as JsonObject
    val present = (extra.getValue("present") as JsonArray).map { it.jsonPrimitive.content }
    val escaped = (extra["escaped"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }.toSet()
    fun scalar(key: String): String {
        val value = requireNotNull(field(key))
        if (key !in escaped) return value
        require(value.startsWith("'") && needsFormulaProtection(value.substring(1)))
        return value.substring(1)
    }
    val json = buildJsonObject {
        val other = extra - "present" - "additionalUrls" - "escaped"
        other.forEach { (key, value) -> put(key, value) }
        for (key in present) {
            if (key == "urls") {
                val additional = extra.getValue("additionalUrls") as JsonArray
                put(key, JsonArray(listOf(JsonPrimitive(scalar("url"))) + additional))
            } else {
                put(key, scalar(key))
            }
        }
    }
    return Json.decodeFromJsonElement(InterchangeItem.serializer(), json)
}
