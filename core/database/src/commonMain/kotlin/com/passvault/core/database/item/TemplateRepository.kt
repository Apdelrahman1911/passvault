@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.core.database.item

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.entity.ItemTemplateEntity
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.item.ItemTemplate
import com.passvault.core.domain.item.TemplateFieldDefinition
import com.passvault.core.domain.item.TemplateFieldKind
import com.passvault.core.domain.item.VaultItemType
import kotlin.time.Clock
import kotlin.uuid.Uuid

class TemplateRepository(
    private val database: VaultDatabase,
    private val session: VaultSessionManager,
    crypto: CryptoEngine,
) {
    private val dao = database.itemEnvelopeDao()
    private val cipher = ItemEnvelopeCipher(crypto)

    private class Revision(val template: ItemTemplate, val deleted: Boolean)

    suspend fun create(template: ItemTemplate): ItemTemplate = session.withUnlockedSession { key ->
        val now = Clock.System.now().toEpochMilliseconds()
        template.copy(id = uuid(), revision = uuid(), createdAt = now, updatedAt = now).also {
            persist(it, key, deleted = false)
        }
    }

    suspend fun edit(template: ItemTemplate): ItemTemplate = append(template, deleted = false)

    suspend fun delete(template: ItemTemplate) {
        append(template, deleted = true)
    }

    suspend fun list(): List<ItemTemplate> = session.withUnlockedSession { key ->
        val active = mutableListOf<ItemTemplate>()
        for (revision in latest(key).values) {
            if (revision.deleted) revision.template.clearSecrets() else active.add(revision.template)
        }
        active
    }

    suspend fun getRevision(id: String, revision: String): ItemTemplate? = session.withUnlockedSession { key ->
        val decoded = dao.template(revision)?.let { decode(it, key) } ?: return@withUnlockedSession null
        if (!decoded.deleted && decoded.template.id == id) {
            decoded.template
        } else {
            decoded.template.clearSecrets()
            null
        }
    }

    internal suspend fun verifyAll() = session.withUnlockedSession { key ->
        var after = ""
        while (true) {
            val page = dao.templates(after, 8)
            if (page.isEmpty()) break
            for (row in page) {
                decode(row, key).template.clearSecrets()
            }
            after = page.last().id
        }
    }

    private suspend fun append(
        template: ItemTemplate, deleted: Boolean,
    ): ItemTemplate = session.withUnlockedSession { key ->
        database.useWriterConnection { connection ->
            connection.immediateTransaction {
                val all = latest(key)
                try {
                    val current = requireNotNull(all[template.id])
                    check(!current.deleted && current.template.revision == template.revision)
                    val now = maxOf(Clock.System.now().toEpochMilliseconds(), current.template.updatedAt + 1)
                    val next = template.copy(revision = uuid(), createdAt = current.template.createdAt, updatedAt = now)
                    persist(next, key, deleted)
                    next
                } finally {
                    all.values.forEach { it.template.clearSecrets() }
                }
            }
        }
    }

    private suspend fun latest(key: ByteArray): Map<String, Revision> {
        val result = mutableMapOf<String, Revision>()
        var after = ""
        while (true) {
            val page = dao.templates(after, 8)
            if (page.isEmpty()) return result
            for (row in page) {
                val revision = decode(row, key)
                val prior = result[revision.template.id]
                if (prior == null || revision.template.updatedAt > prior.template.updatedAt) {
                    prior?.template?.clearSecrets()
                    result[revision.template.id] = revision
                } else {
                    revision.template.clearSecrets()
                }
            }
            after = page.last().id
        }
    }

    private fun ItemTemplate.clearSecrets() {
        name.clear()
        fields.forEach { it.label.clear() }
    }

    private suspend fun persist(t: ItemTemplate, key: ByteArray, deleted: Boolean) {
        val data = encodeItemCbor {
            array(9)
            integer(1)
            text(t.id)
            text(t.revision)
            secret(t.name)
            integer(t.baseType.wireId.toLong())
            list(t.fields) {
                array(5)
                text(it.id)
                secret(it.label)
                text(it.kind.name)
                bool(it.hidden)
                bool(it.required)
            }
            integer(t.createdAt)
            integer(t.updatedAt)
            bool(deleted)
        }
        try {
            val encrypted = cipher.encrypt(key, vaultId(), ItemPurpose.TEMPLATE, t.revision, t.revision, data)
            try {
                val payload = CryptoEnvelope.encode(encrypted)
                dao.insert(ItemTemplateEntity(t.revision, t.revision, encrypted.nonce, payload))
            } finally {
                encrypted.clear()
            }
        } finally {
            data.fill(0)
        }
    }

    private suspend fun decode(row: ItemTemplateEntity, key: ByteArray): Revision {
        require(row.id == row.revisionId)
        val data = cipher.decrypt(key, vaultId(), ItemPurpose.TEMPLATE, row.id, row.revisionId, row.nonce, row.payload)
        val reader = ItemReader(data)
        return try {
            with(reader) {
                array(9)
                require(integer() == 1L)
                val template = ItemTemplate(
                    id = text(), revision = text().also { require(it == row.id) }, name = secret(),
                    baseType = requireNotNull(VaultItemType.fromWireId(int())),
                    fields = list {
                        array(5)
                        TemplateFieldDefinition(text(), secret(), TemplateFieldKind.valueOf(text()), bool(), bool())
                    },
                    createdAt = integer(), updatedAt = integer(),
                )
                Revision(template, bool()).also { finish() }
            }
        } finally {
            reader.clearOnFailure()
            data.fill(0)
        }
    }

    private suspend fun vaultId() = requireNotNull(database.vaultBackupDao().getVaultMetadata()).vaultId
    private fun uuid() = Uuid.random().toString()
}
