package com.passvault.core.interchange

import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.InterchangeWarning
import com.passvault.core.interchange.model.InterchangeItemType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class GenericCsvColumnMapping(val columns: Map<String, Int> = emptyMap(), val delimiter: Char = ',') {
    init {
        require(delimiter in listOf(',', ';', '\t'))
        require(columns.values.distinct().size == columns.size)
    }
}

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
    var extras = 0
    val items = mutableListOf<InterchangeItem>()
    require(mapping.columns.values.all { it in header.indices })
    for (row in rows) {
        require(row.size == header.size)
        val used = mutableSetOf<Int>()
        fun field(vararg names: String): String? {
            val index = mapping.columns[names.first()] ?: names.firstNotNullOfOrNull { name ->
                header.indexOf(name).takeIf { it >= 0 }
            }
            return index?.let { used.add(it); row[it] }
        }
        val type = field("type")
        val record = field("passvault_extra")
        val item = if (record != null) {
            decodeCsvRecord(record) { key -> field(key) }
        } else {
            InterchangeItem(
                title = requireNotNull(field("title", "name")),
                type = InterchangeItemType.entries.find { it.name.equals(type, true) }
                    ?: if (type == "note") InterchangeItemType.SecureNote else InterchangeItemType.Login,
                username = field("username", "login_username"),
                password = field("password", "login_password"),
                urls = field("url", "website", "login_uri").orEmpty().lines().filter(String::isNotEmpty),
                notes = field("notes", "note"),
                totp = field("totp", "otpauth", "login_totp", "one-time password"),
                folder = field("folder", "group")?.takeIf(String::isNotEmpty),
                favorite = field("favorite") in setOf("1", "true"),
                reprompt = field("reprompt")?.toIntOrNull(),
                customFields = field("fields").orEmpty().lines().filter(String::isNotEmpty).map {
                    InterchangeCustomField(it.substringBefore(':'), it.substringAfter(':', "").removePrefix(" "))
                },
            )
        }
        val custom = if (record == null) labels.indices.filter { it !in used }.map { index ->
            InterchangeCustomField(labels[index], row[index], hidden = true)
        } else emptyList()
        extras += custom.size
        items.add(if (custom.isEmpty()) item else item.copy(customFields = item.customFields + custom))
    }
    val warnings = if (extras == 0) emptyList() else listOf(InterchangeWarning("EXTRA_COLUMNS_PRESERVED", extras))
    return ImportPlan(items, warnings = warnings)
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
