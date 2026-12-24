package com.passvault.core.interchange

import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeAttachment
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeFolder
import com.passvault.core.interchange.model.InterchangeItem
import kotlin.io.encoding.Base64
import okio.Buffer
import okio.GzipSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class XmlNode(val name: String, val attributes: Map<String, String>) {
    val children = mutableListOf<XmlNode>()
    val text = StringBuilder()
    fun child(name: String) = children.firstOrNull { it.name == name }
    fun value(name: String) = child(name)?.text?.toString()
}

private val declarationEncoding = Regex("""encoding\s*=\s*["']([^"']+)["']""")

internal expect fun xmlTree(text: String): XmlNode

internal fun keepassXml(
    text: String,
    headerHash: ByteArray? = null,
    unwrap: ((ByteArray) -> ByteArray)? = null,
    innerBinaries: List<String> = emptyList(),
): ImportPlan {
    validateKeepassXmlHeader(text)
    val root = xmlTree(text)
    require(root.name == "KeePassFile")
    unprotectKeepassNodes(root, unwrap)
    root.child("Meta")?.value("HeaderHash")?.let {
        require(headerHash == null || Base64.decode(it).contentEquals(headerHash))
    }
    val binaries = innerBinaries.mapIndexed { index, content -> index.toString() to content }.toMap() +
        xmlBinaries(root.child("Meta")?.child("Binaries"))
    val context = KeepassCollectContext(
        recycleBinUuid = keepassRecycleBinUuid(root),
        binaries = binaries,
        items = mutableListOf(),
        folders = mutableListOf(),
    )
    requireNotNull(root.child("Root")).children.filter { it.name == "Group" }.forEach {
        collectKeepassGroup(it, null, context)
    }
    return ImportPlan(context.items, context.folders)
}

private class KeepassCollectContext(
    val recycleBinUuid: String?,
    val binaries: Map<String, String>,
    val items: MutableList<InterchangeItem>,
    val folders: MutableList<InterchangeFolder>,
)

private fun validateKeepassXmlHeader(text: String) {
    require('\u0000' !in text && "<!DOCTYPE" !in text && "<!ENTITY" !in text)
    if (text.startsWith("<?xml")) {
        val declaration = text.substringBefore("?>")
        require(declaration.length <= 1024)
        val encoding = declarationEncoding.find(declaration)?.groupValues?.get(1)
        require(encoding == null || encoding.equals("UTF-8", ignoreCase = true))
    }
}

private fun unprotectKeepassNodes(node: XmlNode, unwrap: ((ByteArray) -> ByteArray)?) {
    if (node.attributes["Protected"].equals("True", true)) {
        val value = requireNotNull(unwrap)(Base64.decode(node.text.toString()))
        node.text.clear().append(value.decodeToString(throwOnInvalidSequence = true))
        value.fill(0)
    }
    node.children.forEach { unprotectKeepassNodes(it, unwrap) }
}

private fun collectKeepassGroup(node: XmlNode, parent: String?, context: KeepassCollectContext) {
    val groupUuid = node.value("UUID")
    if (context.recycleBinUuid != null && groupUuid == context.recycleBinUuid) return
    val path = listOfNotNull(parent, node.value("Name")).filter(String::isNotEmpty).joinToString("/")
    if (path.isNotEmpty()) context.folders.add(InterchangeFolder(path, groupUuid))
    node.children.filter { it.name == "Entry" }.mapTo(context.items) {
        entry(it, path.takeIf(String::isNotEmpty), context.binaries)
    }
    node.children.filter { it.name == "Group" }.forEach {
        collectKeepassGroup(it, path, context)
    }
}

private fun keepassRecycleBinUuid(root: XmlNode): String? = root.child("Meta")
    ?.takeIf { it.value("RecycleBinEnabled").equals("True", ignoreCase = true) }
    ?.value("RecycleBinUUID")
    ?.takeIf(String::isNotBlank)

internal val standardKeys = setOf("Title", "UserName", "Password", "URL", "Notes", "otp")

private fun entry(node: XmlNode, folder: String?, binaries: Map<String, String>): InterchangeItem {
    val pairs = node.children.filter { it.name == "String" }
    val fields = pairs.associate { requireNotNull(it.value("Key")) to it.value("Value").orEmpty() }
    val history = node.child("History")?.children.orEmpty().filter { it.name == "Entry" }
    val totpUri = fields["otp"]?.takeIf(String::isNotBlank) ?: keepassTimeOtpUri(fields)
    val native = InterchangeItem(
        title = fields["Title"].orEmpty(), username = fields["UserName"], password = fields["Password"],
        urls = listOfNotNull(fields["URL"]?.takeIf(String::isNotBlank)), notes = fields["Notes"], totp = totpUri,
        folder = folder, sourceItemId = node.value("UUID"),
        tags = node.value("Tags").orEmpty().split(';', ',').map(String::trim).filter(String::isNotEmpty),
        attachments = node.children.filter { it.name == "Binary" }.mapNotNull { binary ->
            val name = requireNotNull(binary.value("Key"))
            val value = requireNotNull(binary.child("Value"))
            val reference = value.attributes["Ref"]
            val content = if (reference == null) {
                value.text.toString()
            } else {
                binaries[reference] ?: return@mapNotNull null
            }
            InterchangeAttachment(name, content)
        },
        customFields = pairs.filter { it.value("Key") !in standardKeys }.map {
            InterchangeCustomField(it.value("Key").orEmpty(), it.value("Value").orEmpty(),
                it.child("Value")?.attributes.orEmpty().any { (key, value) ->
                    key in setOf("Protected", "ProtectInMemory") && value.equals("True", true)
                })
        },
        metadata = buildJsonObject {
            if (history.isNotEmpty()) put("history", Json.parseToJsonElement(Json.encodeToString(history.map {
                entry(it, folder, binaries)
            })))
        },
    )
    val extension = node.child("CustomData")?.children?.singleOrNull { it.value("Key") == PORTABLE_FIELDS }
        ?.value("Value") ?: return native
    val supplement = boundedJson(extension) as JsonObject
    val record = Json.encodeToJsonElement(InterchangeItem.serializer(), native) as JsonObject
    val restored = buildJsonObject {
        record.forEach { (key, value) -> put(key, value) }
        for ((key, value) in supplement) {
            if (key == "additionalUrls") {
                put("urls", JsonArray(
                    native.urls.map(::JsonPrimitive) + value as JsonArray,
                ))
            } else {
                require(key in portableKeys || key == "customFields")
                put(key, value)
            }
        }
    }
    return Json.decodeFromJsonElement(InterchangeItem.serializer(), restored)
}

private fun keepassTimeOtpUri(fields: Map<String, String>): String? {
    val secret = fields["TimeOtp-Secret-Base32"]?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val period = fields["TimeOtp-Period"]?.toIntOrNull() ?: 30
    val digits = fields["TimeOtp-Length"]?.toIntOrNull() ?: 6
    val algo = when (fields["TimeOtp-Algorithm"]?.uppercase()) {
        "HMAC-SHA-256", "SHA256" -> "SHA256"
        "HMAC-SHA-512", "SHA512" -> "SHA512"
        else -> "SHA1"
    }
    return "otpauth://totp/PassVault?secret=$secret&algorithm=$algo&digits=$digits&period=$period"
}

private fun xmlBinaries(node: XmlNode?): Map<String, String> {
    var remaining = MAX_BYTES
    return node?.children.orEmpty().filter { it.name == "Binary" }.associate { binary ->
        val id = binary.attributes.getValue("ID")
        val bytes = Base64.decode(binary.text.toString())
        val plain = if (binary.attributes["Compressed"].equals("True", true)) {
            GzipSource(Buffer().write(bytes)).bounded(remaining)
        } else bytes
        require(plain.size <= remaining)
        remaining -= plain.size
        id to Base64.encode(plain)
    }
}
