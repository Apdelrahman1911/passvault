package com.passvault.core.database.item

import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CustomField
import com.passvault.core.domain.model.CustomFieldId
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.TagId
import okio.ByteString.Companion.encodeUtf8

class UnsupportedItemFormatException internal constructor(val version: Long, val typeId: Int? = null) :
    IllegalStateException("Item uses an unsupported storage format")

internal object ItemStateCodec {
    private const val FIELD_COUNT = 18

    fun encode(item: VaultItem): ByteArray = encodeItemCbor {
        array(FIELD_COUNT)
        integer(1)
        text(item.id.value)
        text(item.revision)
        secret(item.title)
        integer(item.body.type.wireId.toLong())
        writeBody(item.body)
        optional(item.notes, ::secret)
        list(item.fields) {
            array(4)
            text(it.id.value)
            text(it.name)
            secret(it.value)
            bool(it.isSecret)
        }
        optional(item.folder) { text(it.value) }
        list(item.tags.sortedWith(tagOrder)) { text(it.value) }
        list(item.attachments) { text(it.value) }
        bool(item.favorite)
        integer(item.createdAt)
        integer(item.updatedAt)
        optional(item.lastUsedAt, ::integer)
        optional(item.expiresAt, ::integer)
        optional(item.deletedAt, ::integer)
        optional(item.trashPurgeAt, ::integer)
    }

    fun decode(bytes: ByteArray, owner: String, revision: String): VaultItem {
        val reader = ItemReader(bytes)
        return try {
            val item = reader.readItem(owner, revision)
            reader.finish()
            item
        } finally {
            reader.clearOnFailure()
        }
    }

    private fun ItemReader.readItem(owner: String, revision: String): VaultItem {
        val size = arraySize()
        require(size > 0)
        val version = integer()
        if (version > 1) throw UnsupportedItemFormatException(version)
        require(version == 1L && size == FIELD_COUNT)
        require(text() == owner && text() == revision)
        val title = secret()
        val wireId = int()
        val type = VaultItemType.fromWireId(wireId) ?: throw UnsupportedItemFormatException(version, wireId)
        return VaultItem(
            id = CredentialId(owner), revision = revision, title = title, body = readBody(type),
            notes = optional(::secret),
            fields = list {
                array(4)
                CustomField(CustomFieldId(text()), text(), secret(), bool())
            },
            folder = optional { FolderId(text()) },
            tags = list { TagId(text()) }.also { tags ->
                require(tags.zipWithNext().all { (a, b) -> tagOrder.compare(a, b) < 0 })
            }.toSet(),
            attachments = list { AttachmentId(text()) }, favorite = bool(),
            createdAt = integer(), updatedAt = integer(), lastUsedAt = optional(::integer),
            expiresAt = optional(::integer), deletedAt = optional(::integer), trashPurgeAt = optional(::integer),
        )
    }

    private val tagOrder = compareBy<TagId> { it.value.encodeUtf8().size }.thenBy { it.value.encodeUtf8() }
}
