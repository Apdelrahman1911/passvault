package com.passvault.core.interchange

import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeFolder
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.InterchangeItemType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.passvault.core.interchange.model.InterchangeWarning
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.contentOrNull
internal fun JsonObject.objects(key: String): List<JsonObject> = when (val value = this[key]) {
    null, JsonNull -> emptyList()
    is JsonArray -> value.map(JsonElement::jsonObject)
    else -> throw IllegalArgumentException("Invalid collection")
}

internal fun genericJson(root: JsonElement): ImportPlan {
    val rows = root as? JsonArray ?: root.jsonObject["items"] as JsonArray
    require(rows.size <= 100_000)
    val serializer = InterchangeItem.serializer()
    val descriptor = serializer.descriptor
    val keys = (0 until descriptor.elementsCount).map(descriptor::getElementName).toSet()
    var unknown = 0
    val items = rows.map { element ->
        val record = element.jsonObject
        val extras = record.filterKeys { it !in keys }
        unknown += extras.size
        val canonical = buildJsonObject {
            record.filterKeys { it in keys }.forEach { (key, value) -> put(key, value) }
            if (extras.isNotEmpty()) {
                put("metadata", JsonObject((record["metadata"] as? JsonObject).orEmpty() +
                    ("genericFields" to JsonObject(extras))))
            }
        }
        Json.decodeFromJsonElement(serializer, canonical)
    }
    val warnings = if (unknown == 0) emptyList() else listOf(InterchangeWarning("EXTRA_FIELDS_PRESERVED", unknown))
    return ImportPlan(items, warnings = warnings)
}

internal val bitwardenTypes = listOf(
    InterchangeItemType.Custom, InterchangeItemType.Login, InterchangeItemType.SecureNote,
    InterchangeItemType.CreditCard, InterchangeItemType.Identity,
)

internal fun bitwarden(root: JsonObject): ImportPlan {
    require(root.str("encrypted") in listOf(null, "false"))
    val folders = root.objects("folders").associate { requireNotNull(it.str("id")) to requireNotNull(it.str("name")) }
    require(root["items"] is JsonArray)
    val items = root.objects("items")
        .filter { it.str("deletedDate") == null }
        .map { row ->
            val login = row["login"] as? JsonObject
            val uris = login?.objects("uris").orEmpty().filter { it.str("uri") != null }
            val folderId = row.str("folderId")
            InterchangeItem(
                title = requireNotNull(row.str("name")),
                type = bitwardenTypes.getOrElse(row.str("type")?.toIntOrNull() ?: 0) { InterchangeItemType.Custom },
                username = login?.str("username"), password = login?.str("password"), totp = login?.str("totp"),
                urls = uris.map { requireNotNull(it.str("uri")) }, notes = row.str("notes"),
                uriMatch = uris.map { it["match"]?.jsonPrimitive?.intOrNull },
                folder = folderId?.let(folders::get), sourceFolderId = folderId, sourceItemId = row.str("id"),
                card = row["card"] as? JsonObject, identity = row["identity"] as? JsonObject,
                favorite = row.str("favorite") == "true", reprompt = row.str("reprompt")?.toIntOrNull(),
                customFields = row.objects("fields").map {
                    InterchangeCustomField(it.str("name").orEmpty(), it.str("value").orEmpty(), it.str("type") == "1")
                },
                metadata = buildJsonObject { put("bitwarden", row) },
            )
        }
    return ImportPlan(items, folders.map { InterchangeFolder(it.value, it.key) })
}

internal fun onePassword(root: JsonObject): ImportPlan {
    require(root["accounts"] is JsonArray)
    return ImportPlan(root.objects("accounts").flatMap { account ->
        account.objects("vaults").flatMap { vault ->
            vault.objects("items")
                .filter { it.str("state")?.lowercase() !in setOf("archived", "trashed") }
                .map { item ->
                    onePasswordItem(
                        item,
                        account.getValue("attrs").jsonObject,
                        vault.getValue("attrs").jsonObject,
                    )
                }
        }
    })
}

internal val categories = mapOf(
    "001" to InterchangeItemType.Login,
    "005" to InterchangeItemType.Login,
    "002" to InterchangeItemType.CreditCard,
    "003" to InterchangeItemType.SecureNote,
    "004" to InterchangeItemType.Identity,
    "100" to InterchangeItemType.LicenseKey,
    "101" to InterchangeItemType.BankAccount,
    "102" to InterchangeItemType.DatabaseCredential,
    "103" to InterchangeItemType.DriversLicense,
    "106" to InterchangeItemType.Passport,
    "109" to InterchangeItemType.WiFiCredential,
    "110" to InterchangeItemType.ServerCredential,
    "114" to InterchangeItemType.SshKey,
    "112" to InterchangeItemType.ApiCredential,
    "006" to InterchangeItemType.EncryptedFile,
)

private fun onePasswordItem(item: JsonObject, account: JsonObject, vault: JsonObject): InterchangeItem {
    val overview = item.getValue("overview").jsonObject
    val details = item.getValue("details").jsonObject
    val fields = onePasswordLoginFields(details)
    val sections = details.objects("sections")
    val sectionFields = sections.flatMap { it.objects("fields") }
    val metadata = buildJsonObject {
        put("sourceAccountId", account["uuid"]!!)
        put("sourceVaultId", vault["uuid"]!!)
        put("vault", vault["name"]!!)
        put("sections", JsonArray(sections))
        put("sourceCategory", item["categoryUuid"]!!)
        item["favIndex"]?.let { put("favoriteIndex", it) }
        listOf("createdAt", "updatedAt", "state").forEach { key -> item[key]?.let { put(key, it) } }
        put("onePassword", item)
    }
    val type = categories[item.str("categoryUuid")] ?: InterchangeItemType.Custom
    return InterchangeItem(
        title = requireNotNull(overview.str("title")), type = type, username = fields["username"],
        password = fields["password"], notes = details.str("notesPlain"), sourceItemId = item.str("uuid"),
        urls = overview.objects("urls").mapNotNull { it.str("url") }
            .ifEmpty { listOfNotNull(overview.str("url")?.takeIf(String::isNotEmpty)) },
        tags = (overview["tags"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull },
        customFields = sectionFields.mapNotNull(::onePasswordSectionField),
        totp = sectionFields.firstNotNullOfOrNull { (it["value"] as? JsonObject)?.str("totp") },
        favorite = (item.str("favIndex")?.toIntOrNull() ?: 0) > 0, metadata = metadata,
    )
}

private fun onePasswordLoginFields(details: JsonObject): Map<String?, String?> = buildMap {
    for (loginField in details.objects("loginFields")) {
        val designation = loginField.str("designation")
        val value = loginField.str("value")
        if (designation != null && (!containsKey(designation) || !value.isNullOrEmpty())) {
            put(designation, value)
        }
    }
}

private val onePasswordTextValueKeys = listOf(
    "string", "email", "phone", "url", "menu", "creditCardType", "gender", "reference",
)

private val onePasswordPrimitiveValueKeys = listOf("monthYear", "date")

private fun onePasswordSectionField(field: JsonObject): InterchangeCustomField? {
    val value = field["value"] as? JsonObject ?: return null
    val isTotp = value.str("totp") != null
    val hidden = value.str("concealed") ?: value.str("creditCardNumber")
    val content = if (isTotp) {
        null
    } else {
        hidden
            ?: onePasswordTextValueKeys.firstNotNullOfOrNull(value::str)
            ?: onePasswordPrimitiveValueKeys.firstNotNullOfOrNull { value[it]?.jsonPrimitive?.contentOrNull }
    }
    return content?.let { InterchangeCustomField(field.str("title").orEmpty(), it, hidden != null) }
}

