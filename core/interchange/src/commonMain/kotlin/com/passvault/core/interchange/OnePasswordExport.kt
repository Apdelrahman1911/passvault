package com.passvault.core.interchange

import com.passvault.core.interchange.model.InterchangeAttachment
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.InterchangeItemType
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun exportOnePassword(items: List<InterchangeItem>): ByteArray {
    val members = linkedMapOf<String, ByteArray>()
    val vault = buildJsonObject {
        put("attrs", buildJsonObject {
            put("uuid", id(1))
            put("name", "PassVault")
            put("type", "P")
        })
        put("items", JsonArray(items.mapIndexed { index, item ->
            val document = item.documentAttachment()?.let { attachment ->
                val key = id(index + items.size + 2)
                val bytes = Base64.decode(attachment.contentBase64)
                members["files/${key}___${attachment.name}"] = bytes
                buildJsonObject {
                    put("documentId", key)
                    put("fileName", attachment.name)
                    put("decryptedSize", bytes.size)
                }
            }
            record(item, index, document)
        }))
    }
    val account = buildJsonObject {
        put("attrs", buildJsonObject {
            put("uuid", id(0))
            put("name", "PassVault")
            put("accountName", "PassVault")
            put("email", "")
            put("domain", "")
        })
        put("vaults", JsonArray(listOf(vault)))
    }
    val data = buildJsonObject { put("accounts", JsonArray(listOf(account))) }
    val attributes = """{"version":3,"description":"PassVault export","createdAt":0}"""
    return storedZip(
        mapOf(
            "export.attributes" to attributes.encodeToByteArray(),
            "export.data" to data.toString().encodeToByteArray(),
        ) + members,
    )
}

private fun id(index: Int): String = buildString {
    val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
    for (shift in 25 downTo 0 step 5) append(alphabet[(index ushr shift) and 31])
}.padStart(26, 'a')

internal fun InterchangeItem.documentAttachment(): InterchangeAttachment? {
    if (type != InterchangeItemType.EncryptedFile) return null
    return attachments.firstOrNull()?.takeIf {
        it.name.isNotBlank() && it.name.length <= 255 && it.name.none { c -> c in "/\\:\u0000" } &&
            runCatching { Base64.decode(it.contentBase64) }.isSuccess
    }
}

private fun record(item: InterchangeItem, index: Int, document: JsonObject?) = buildJsonObject {
    put("uuid", id(index + 2))
    put("categoryUuid", categories.entries.first { it.value == item.type }.key)
    put("state", "active")
    put("favIndex", if (item.favorite) 1 else 0)
    put("createdAt", 0)
    put("updatedAt", 0)
    put("overview", buildJsonObject {
        put("title", item.title)
        put("url", item.urls.firstOrNull().orEmpty())
        put("urls", JsonArray(item.urls.map { url ->
            buildJsonObject { put("url", url); put("label", "") }
        }))
        put("tags", JsonArray(item.tags.map(::JsonPrimitive)))
    })
    put("details", buildJsonObject {
        document?.let { put("documentAttributes", it) }
        put("notesPlain", item.notes.orEmpty())
        put("loginFields", JsonArray(listOfNotNull(
            item.username?.let { loginField("username", "E", it) },
            item.password?.let { loginField("password", "P", it) },
        )))
        val fields = item.customFields.mapIndexed { ordinal, field ->
            sectionField("custom$ordinal", field.name, if (field.hidden) "concealed" else "string", field.value)
        } + listOfNotNull(item.totp?.let { sectionField("otp", "OTP", "totp", it) })
        put("sections", JsonArray(listOf(buildJsonObject {
            put("title", "PassVault")
            put("name", "passvault")
            put("fields", JsonArray(fields))
        })))
    })
}

private fun loginField(name: String, type: String, value: String) = buildJsonObject {
    put("designation", name)
    put("name", name)
    put("type", type)
    put("value", value)
}

private fun sectionField(id: String, title: String, type: String, value: String): JsonObject = buildJsonObject {
    put("id", id)
    put("title", title)
    put("value", buildJsonObject { put(type, value) })
}
