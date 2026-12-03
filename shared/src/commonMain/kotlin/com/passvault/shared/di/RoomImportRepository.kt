@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.shared.di

import com.passvault.core.database.repository.RoomImportBatchBackend
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CustomField
import com.passvault.core.domain.model.CustomFieldId
import com.passvault.core.domain.model.Folder
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.TagId
import com.passvault.core.interchange.StoredItem
import com.passvault.core.interchange.VaultImportChanges
import com.passvault.core.interchange.VaultImportInventory
import com.passvault.core.interchange.VaultImportRepository
import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeFolder
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.InterchangeItemType
import com.passvault.core.otp.TotpService
import com.passvault.shared.navigation.adapters.fields
import com.passvault.shared.navigation.adapters.payload
import com.passvault.shared.navigation.adapters.withEditedFields
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock
import kotlin.uuid.Uuid

internal class RoomImportRepository(
    private val backend: Lazy<RoomImportBatchBackend>,
    private val session: ExpansionSession,
    private val otp: TotpService,
) : VaultImportRepository {
    override fun read(): VaultImportInventory = runBlocking {
        session.requireCurrent()
        val inventory = backend.value.read()
        try {
            session.requireCurrent()
            val folders = destinationFolders(inventory.folders)
            val labels = inventory.tags.associate { it.id to it.name }
            // ImportCoordinator only indexes title, username, type and URL. Keep passwords out of its index.
            VaultImportInventory(inventory.revision, inventory.items.map { item ->
                val login = item.body as? ItemPayload.Login
                StoredItem(item.id.value, InterchangeItem(
                    item.title.toStringUnsafe(), item.body.type.importType(),
                    username = login?.username?.toStringUnsafe(),
                    urls = login?.urls.orEmpty().map { it.toStringUnsafe() },
                    tags = item.tags.mapNotNull(labels::get),
                ))
            }, folders, inventory.tags)
        } finally {
            inventory.items.forEach(VaultItem::clearSensitiveValues)
        }
    }

    override fun publish(expected: VaultImportInventory, changes: VaultImportChanges) {
        val paths = expected.folders.associate { it.path to FolderId(requireNotNull(it.sourceId)) }.toMutableMap()
        val folders = mutableListOf<Folder>()
        fun resolve(path: String): FolderId {
            var parent: FolderId? = null
            var prefix = ""
            for (name in path.split('/')) {
                require(name.isNotBlank())
                prefix = if (prefix.isEmpty()) name else "$prefix/$name"
                parent = paths.getOrPut(prefix) {
                    val id = FolderId(Uuid.random().toString())
                    folders += Folder(id, parent, name, null, 0, Clock.System.now())
                    id
                }
            }
            return requireNotNull(parent)
        }
        val creates = mutableListOf<VaultItem>()
        val updates = mutableListOf<VaultItem>()
        try {
            runBlocking {
                session.requireCurrent()
                validateImportUpdates(expected, changes)
                changes.folders.forEach { resolve(it.path) }
                val tags = expected.tags.associate { it.name.tagKey() to it.id }
                for (row in changes.creates) creates += row.toVaultItem(otp, row.item.folder?.let(::resolve), tags)
                for (row in changes.updates) {
                    updates += row.toVaultItem(otp, row.item.folder?.let(::resolve), tags)
                }
                backend.value.publish(expected.revision, folders, creates, updates)
            }
        } finally {
            creates.forEach(VaultItem::clearSensitiveValues)
            updates.forEach(VaultItem::clearSensitiveValues)
        }
    }
}

internal fun destinationFolders(folders: List<Folder>): List<InterchangeFolder> {
    val byId = folders.associateBy(Folder::id)
    val known = mutableMapOf<FolderId, String>()
    for (folder in folders) {
        var next: Folder? = folder
        val chain = linkedSetOf<FolderId>()
        while (next != null && next.id !in known) {
            require(next.name.isNotBlank() && '/' !in next.name && chain.add(next.id)) { "Ambiguous folder path" }
            next = next.parentId?.let(byId::getValue)
        }
        var prefix = next?.let { known.getValue(it.id) }
        for (id in chain.toList().asReversed()) {
            val name = byId.getValue(id).name
            prefix = if (prefix == null) name else "$prefix/$name"
            known[id] = prefix
        }
    }
    require(known.values.distinct().size == known.size) { "Ambiguous folder path" }
    return known.map { (id, path) -> InterchangeFolder(path, id.value) }
}

internal fun VaultItemType.importType(): InterchangeItemType = when (this) {
    VaultItemType.API_KEY -> InterchangeItemType.ApiCredential
    VaultItemType.CUSTOM_TEMPLATE -> InterchangeItemType.Custom
    else -> InterchangeItemType.entries.single { it.name.equals(name.replace("_", ""), ignoreCase = true) }
}

internal fun StoredItem.toVaultItem(
    otp: TotpService,
    folder: FolderId?,
    tagIds: Map<String, TagId> = emptyMap(),
): VaultItem {
    require(item.attachments.isEmpty()) { "Attachment import requires transactional file staging" }
    require(item.reprompt in listOf(null, 0) && item.uriMatch.all { it == null }) { "Unsupported access policy" }
    val tags = item.tags.mapTo(mutableSetOf()) { tagIds.getValue(it.tagKey()) }
    val body = item.payload(otp)
    val fields = item.preservedFields()
    return VaultItem(
        CredentialId(id), "", SensitiveText.from(item.title), body,
        notes = item.notes?.takeUnless { body is ItemPayload.SecureNote && item.payloadMetadata() == null }
            ?.let(SensitiveText::from),
        fields = fields, folder = folder, tags = tags, favorite = item.favorite,
        expiresAt = item.expiresAt, createdAt = 0, updatedAt = 0,
    )
}

private fun InterchangeItem.preservedFields() = buildList {
    fun preserve(name: String, value: String?, hidden: Boolean = true) {
        if (value != null) {
            add(CustomField(CustomFieldId(Uuid.random().toString()), name, SensitiveText.from(value), hidden))
        }
    }
    customFields.forEach { preserve(it.name, it.value, it.hidden) }
    if (type != InterchangeItemType.Login) {
        preserve("username", username)
        preserve("password", password)
        urls.forEach { preserve("url", it) }
        preserve("totp", totp)
    }
    val extra = metadata.filterKeys { it != PAYLOAD_METADATA }
    preserve("Source metadata", extra.takeIf { it.isNotEmpty() }?.let(::JsonObject)?.toString())
    if (payloadMetadata() == null) {
        preserve("Source card", card?.toString())
        preserve("Source identity", identity?.toString())
    }
    preserve("Source item ID", sourceItemId)
    preserve("Source folder ID", sourceFolderId)
}

private fun InterchangeItem.payload(otp: TotpService): ItemPayload {
    val kind = VaultItemType.entries.firstOrNull { it.importType() == type }
        ?: error("Unsupported standalone passkey metadata")
    val payload = payloadMetadata()
    return when (kind) {
        VaultItemType.CUSTOM_TEMPLATE -> ItemPayload.CustomTemplate(
            payload.value("templateId") ?: sourceItemId ?: Uuid.random().toString(),
            payload.value("templateRevision") ?: "imported",
        )
        VaultItemType.ENCRYPTED_FILE -> ItemPayload.EncryptedFile(emptyList())
        else -> mapPayload(kind, payload, otp)
    }
}

@Suppress("TooGenericExceptionCaught") // Clear the initialized payload before propagating any mapping failure.
private fun InterchangeItem.mapPayload(kind: VaultItemType, payload: JsonObject?, otp: TotpService): ItemPayload {
    val initial = kind.payload(List(kind.fields().size) { "" })
    val edits = vendorFields() + payload.orEmpty().mapValues { (_, value) ->
        requireNotNull((value as? JsonPrimitive)?.contentOrNull)
    }
    return try {
        val result = initial.withEditedFields(edits, otp)
        if (initial is ItemPayload.SecureNote && result is ItemPayload.SecureNote && result.text !== initial.text) {
            initial.clear()
        }
        result
    } catch (failure: Exception) {
        initial.clear()
        throw failure
    }
}

private fun InterchangeItem.vendorFields() = buildMap {
    putAll(metadata.mapNotNull { (key, value) ->
        (value as? JsonPrimitive)?.contentOrNull?.let { key to it }
    })
    when (type) {
        InterchangeItemType.Login -> {
            username?.let { put("username", it) }
            password?.let { put("password", it) }
            put("urls", urls.joinToString("\n"))
            totp?.let { put("otp", it) }
        }
        InterchangeItemType.SecureNote -> notes?.let { put("text", it) }
        InterchangeItemType.CreditCard, InterchangeItemType.DebitCard -> putAll(card.toCardFields())
        InterchangeItemType.Identity -> putAll(identity.toIdentityFields())
        else -> Unit
    }
}

private fun JsonObject?.toCardFields() = mapOf(
    "holder" to value("cardholderName"), "number" to value("number"), "month" to value("expMonth"),
    "year" to value("expYear"), "cvv" to value("code"), "issuer" to value("brand"),
).mapNotNull { (key, value) -> value?.let { key to it } }

private fun JsonObject?.toIdentityFields() = mapOf(
    "fullName" to listOfNotNull(value("firstName"), value("middleName"), value("lastName")).joinToString(" "),
    "address" to listOfNotNull(value("address1"), value("address2"), value("address3"), value("city"),
        value("state"), value("postalCode"), value("country")).joinToString("\n"),
    "email" to value("email"), "phone" to value("phone"), "nationalId" to value("ssn"),
).mapNotNull { (key, value) -> value?.let { key to it } }

private fun InterchangeItem.payloadMetadata() = metadata[PAYLOAD_METADATA] as? JsonObject

private fun JsonObject?.value(key: String) = (this?.get(key) as? JsonPrimitive)?.contentOrNull

internal fun ImportPlan.validateForRoom(otp: TotpService, inventory: VaultImportInventory): ImportPlan {
    val tags = inventory.tags.associate { it.name.tagKey() to it.id }
    items.forEach { item -> StoredItem("preview", item).toVaultItem(otp, null, tags).clearSensitiveValues() }
    return this
}

internal fun validateImportUpdates(inventory: VaultImportInventory, changes: VaultImportChanges) {
    val current = inventory.items.associateBy(StoredItem::id)
    for (row in changes.updates) {
        val existingTags = current.getValue(row.id).item.tags.mapTo(mutableSetOf(), String::tagKey)
        check(row.item.tags.all { it.tagKey() in existingTags }) {
            "The destination cannot add tags while overwriting an item"
        }
    }
}

private fun String.tagKey() = trim().lowercase()
