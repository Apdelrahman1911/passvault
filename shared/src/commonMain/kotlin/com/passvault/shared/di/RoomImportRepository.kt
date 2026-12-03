@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.shared.di

import com.passvault.core.database.repository.RoomImportBatchBackend
import com.passvault.core.domain.item.CardDetails
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CustomField
import com.passvault.core.domain.model.CustomFieldId
import com.passvault.core.domain.model.Folder
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.interchange.StoredItem
import com.passvault.core.interchange.VaultImportChanges
import com.passvault.core.interchange.VaultImportInventory
import com.passvault.core.interchange.VaultImportRepository
import com.passvault.core.interchange.model.InterchangeFolder
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.InterchangeItemType
import com.passvault.core.otp.TotpParseResult
import com.passvault.core.otp.TotpService
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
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
            // ImportCoordinator only indexes title, username, type and URL. Keep passwords out of its index.
            VaultImportInventory(inventory.revision, inventory.items.map { item ->
                val login = item.body as? ItemPayload.Login
                StoredItem(item.id.value, InterchangeItem(
                    item.title.toStringUnsafe(), item.body.type.importType(),
                    username = login?.username?.toStringUnsafe(),
                    urls = login?.urls.orEmpty().map { it.toStringUnsafe() },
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
                changes.folders.forEach { resolve(it.path) }
                for (row in changes.creates) creates += row.toVaultItem(otp, row.item.folder?.let(::resolve))
                for (row in changes.updates) updates += row.toVaultItem(otp, row.item.folder?.let(::resolve))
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

private fun VaultItemType.importType(): InterchangeItemType = when (this) {
    VaultItemType.API_KEY -> InterchangeItemType.ApiCredential
    VaultItemType.CUSTOM_TEMPLATE -> InterchangeItemType.Custom
    else -> InterchangeItemType.entries.single { it.name.equals(name.replace("_", ""), ignoreCase = true) }
}

internal fun StoredItem.toVaultItem(otp: TotpService, folder: FolderId?): VaultItem {
    val fields = item.customFields.mapTo(mutableListOf()) {
        CustomField(CustomFieldId(Uuid.random().toString()), it.name, SensitiveText.from(it.value), it.hidden)
    }
    fun preserve(name: String, value: String?) {
        if (value != null) {
            fields += CustomField(CustomFieldId(Uuid.random().toString()), name, SensitiveText.from(value), true)
        }
    }
    require(item.reprompt in listOf(null, 0) && item.uriMatch.all { it == null }) { "Unsupported access policy" }
    val body = when (item.type) {
        InterchangeItemType.Login -> ItemPayload.Login(
            username = item.username?.let(SensitiveText::from), password = item.password?.let(SensitiveText::from),
            urls = item.urls.map(SensitiveText::from),
            otp = item.totp?.let { (otp.parse(it) as? TotpParseResult.Success)?.configuration ?: error("Invalid OTP") },
        )
        InterchangeItemType.SecureNote -> ItemPayload.SecureNote(SensitiveText.from(item.notes.orEmpty()))
        InterchangeItemType.CreditCard, InterchangeItemType.DebitCard -> {
            val card = item.card
            val details = CardDetails(card.secret("cardholderName"), card.secret("number"),
                card.value("expMonth")?.toInt(), card.value("expYear")?.toInt(),
                card.secret("code"), null, card.secret("brand"))
            if (item.type == InterchangeItemType.DebitCard) {
                ItemPayload.DebitCard(details)
            } else {
                ItemPayload.CreditCard(details)
            }
        }
        InterchangeItemType.Identity -> ItemPayload.Identity(
            fullName = listOfNotNull(item.identity.value("firstName"), item.identity.value("lastName"))
                .joinToString(" ").takeIf { it.isNotEmpty() }?.let(SensitiveText::from),
            email = item.identity.secret("email"), phone = item.identity.secret("phone"),
        )
        else -> error("Unsupported import item type")
    }
    if (item.type != InterchangeItemType.Login) {
        preserve("username", item.username)
        preserve("password", item.password)
        item.urls.forEach { preserve("url", it) }
        preserve("totp", item.totp)
    }
    preserve("Source metadata", item.metadata.takeIf { it.isNotEmpty() }?.toString())
    preserve("Source card", item.card?.toString())
    preserve("Source identity", item.identity?.toString())
    preserve("Source item ID", item.sourceItemId)
    preserve("Source folder ID", item.sourceFolderId)
    return VaultItem(CredentialId(id), "", SensitiveText.from(item.title), body,
        notes = item.notes?.takeUnless { body is ItemPayload.SecureNote }?.let(SensitiveText::from),
        fields = fields, folder = folder, favorite = item.favorite, createdAt = 0, updatedAt = 0)
}

private fun JsonObject?.value(key: String) = this?.get(key)?.jsonPrimitive?.contentOrNull
private fun JsonObject?.secret(key: String) = value(key)?.let(SensitiveText::from)
