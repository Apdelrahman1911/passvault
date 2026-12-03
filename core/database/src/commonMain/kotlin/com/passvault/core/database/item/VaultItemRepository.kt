@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.core.database.item

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.attachment.DatabaseOnlyAttachmentLifecycleManager
import com.passvault.core.database.attachment.referencesManagedObject
import com.passvault.core.database.attachment.AttachmentRepositoryImpl
import com.passvault.core.database.attachment.AttachmentLifecycleManager
import com.passvault.core.database.entity.ItemHistoryEntity
import com.passvault.core.database.entity.ItemStateEntity
import com.passvault.core.database.repository.CredentialRepositoryImpl
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.Credential
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.TagId
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.security.productivity.BulkOperation
import kotlin.time.Duration.Companion.days
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** The database and session belong to the same slot. All mutations compare the authenticated current revision. */
@Suppress("TooManyFunctions")
class VaultItemRepository(
    private val database: VaultDatabase,
    private val session: VaultSessionManager,
    crypto: CryptoEngine,
    private val legacy: CredentialRepositoryImpl,
    private val attachmentLifecycle: AttachmentLifecycleManager,
    private val maxRevisions: Int = 20,
) {
    private val cipher = ItemEnvelopeCipher(crypto)
    private val dao = database.itemEnvelopeDao()

    init {
        require(maxRevisions in 1..1000)
    }

    suspend fun create(item: VaultItem): VaultItem = session.withUnlockedSession { key ->
        database.useWriterConnection { connection ->
            connection.immediateTransaction {
                createUnlocked(item, CredentialId(uuid()), key)
            }
        }
    }

    internal suspend fun createUnlocked(item: VaultItem, id: CredentialId, key: ByteArray): VaultItem {
        val now = now()
        val fresh = item.copy(
            id = id, revision = uuid(), createdAt = now, updatedAt = now,
            deletedAt = null, trashPurgeAt = null,
        )
        require(fresh.attachments.isEmpty())
        insertAnchor(fresh, key)
        dao.insert(encode(fresh, key, ItemPurpose.STATE))
        return fresh
    }

    suspend fun get(id: CredentialId): VaultItem? = session.withUnlockedSession { key ->
        readCurrent(id, key)?.let { item ->
            if (item.deletedAt == null) item else null.also { item.clearSensitiveValues() }
        }
    }

    /** Authenticated newer records stay readable as opaque ciphertext by format-three backups. */
    suspend fun unsupportedItems(): List<CredentialId> = session.withUnlockedSession { key ->
        buildList {
            var after = ""
            while (true) {
                val rows = dao.states(after, 8)
                if (rows.isEmpty()) break
                for (row in rows) {
                    try {
                        decode(row, key).clearSensitiveValues()
                    } catch (_: UnsupportedItemFormatException) {
                        add(CredentialId(row.credentialId))
                    }
                }
                after = rows.last().credentialId
            }
        }
    }

    suspend fun list(): List<VaultItem> = select { it.deletedAt == null }
    suspend fun trash(): List<VaultItem> = select { it.deletedAt != null }
    suspend fun findExpiringBefore(epochMs: Long): List<VaultItem> =
        select { it.deletedAt == null && it.expiresAt?.let { expiry -> expiry < epochMs } == true }

    suspend fun update(item: VaultItem): VaultItem = mutate(item.id) { previous, _ ->
        check(previous.revision == item.revision && previous.deletedAt == null)
        require(item.deletedAt == null && item.trashPurgeAt == null)
        require(item.attachments == previous.attachments)
        item.copy(createdAt = previous.createdAt)
    }

    suspend fun moveToTrash(id: CredentialId, purgeAt: Long): VaultItem = mutate(id) { prior, _ ->
        check(prior.deletedAt == null)
        val now = now()
        require(purgeAt >= now)
        prior.copy(deletedAt = now, trashPurgeAt = purgeAt)
    }

    suspend fun restoreFromTrash(id: CredentialId): VaultItem = mutate(id) { prior, _ ->
        check(prior.deletedAt != null)
        prior.copy(deletedAt = null, trashPurgeAt = null)
    }

    suspend fun revisions(id: CredentialId): List<String> = session.withUnlockedSession { dao.revisions(id.value) }

    suspend fun restoreRevision(id: CredentialId, revision: String): VaultItem = mutate(id) { _, key ->
        val row = requireNotNull(dao.revision(id.value, revision))
        decode(ItemStateEntity(row.credentialId, row.revisionId, row.nonce, row.payload), key, ItemPurpose.HISTORY)
    }

    suspend fun clearHistory(id: CredentialId) = session.withUnlockedSession { dao.clearRevisions(id.value) }

    suspend fun duplicateItem(id: CredentialId, target: VaultItemRepository = this): VaultItem {
        val from = attachmentLifecycle as? AttachmentRepositoryImpl
        val to = target.attachmentLifecycle as? AttachmentRepositoryImpl
        suspend fun copy(): VaultItem = session.withUnlockedSession { sourceKey ->
            val source = requireNotNull(readCurrent(id, sourceKey))
            check(source.deletedAt == null)
            val rows = database.attachmentDao().getByCredential(id.value)
            suspend fun insert(targetKey: ByteArray) = target.database.useWriterConnection { connection ->
                connection.immediateTransaction {
                    val now = now()
                    val copy = source.copy(
                        id = CredentialId(uuid()), revision = uuid(), createdAt = now, updatedAt = now,
                        folder = source.folder.takeIf { target === this@VaultItemRepository },
                        tags = if (target === this@VaultItemRepository) source.tags else emptySet(),
                        lastUsedAt = null, attachments = emptyList(), body = portableBody(source.body),
                    )
                    target.insertAnchor(copy, targetKey)
                    val ids = rows.associate { row ->
                        AttachmentId(row.id) to requireNotNull(from).copyUnlocked(
                            row, sourceKey, requireNotNull(to), copy.id, targetKey,
                        ).id
                    }
                    val originalBody = copy.body
                    val body = if (originalBody is ItemPayload.EncryptedFile) {
                        ItemPayload.EncryptedFile(originalBody.files.map(ids::getValue))
                    } else copy.body
                    val item = copy.copy(body = body, attachments = ids.values.toList())
                    target.dao.insert(target.encode(item, targetKey, ItemPurpose.STATE))
                    item
                }
            }
            if (session === target.session) insert(sourceKey) else target.session.withUnlockedSession(::insert)
        }
        return if (from != null && to != null) from.withCopyLocks(to) { copy() } else copy()
    }

    private fun portableBody(body: ItemPayload) = when (body) {
        is ItemPayload.SshKey -> ItemPayload.SshKey(body.publicKey, body.privateKey, null, body.passphrase)
        is ItemPayload.Certificate -> ItemPayload.Certificate(
            body.chainPem, body.privatePem, null, body.issuer, body.serial,
        )
        else -> body
    }

    private suspend fun insertAnchor(item: VaultItem, key: ByteArray) {
        val now = Instant.fromEpochMilliseconds(item.updatedAt)
        val anchor = legacy.encryptCredential(item.anchor(), key, now, null)
        check(!database.credentialDao().exists(item.id.value))
        database.credentialDao().updateCredentialWithTagsAndHistory(
            anchor.copy(type = "pv6:item"), item.tags.map { it.value }, null,
        )
    }

    suspend fun permanentlyDelete(id: CredentialId) {
        deleteTrashed(id, expectedRevision = null)
    }

    private suspend fun deleteTrashed(id: CredentialId, expectedRevision: String?) {
        val item = session.withUnlockedSession { key -> decode(requireNotNull(dao.state(id.value)), key) }
        check(item.deletedAt != null && (expectedRevision == null || expectedRevision == item.revision))
        item.clearSensitiveValues()
        attachmentLifecycle.deleteCredentialAndAttachments(id.value, session) {
            database.useWriterConnection { connection ->
                connection.immediateTransaction {
                    check(dao.state(id.value)?.revisionId == item.revision)
                    if (attachmentLifecycle === DatabaseOnlyAttachmentLifecycleManager) {
                        check(database.attachmentDao().getByCredential(id.value).none { it.referencesManagedObject() })
                    }
                    database.credentialDao().deleteCredentialAndRefreshCount(id.value)
                }
            }
        }
    }

    suspend fun purgeExpiredTrash(nowMs: Long) {
        select { it.deletedAt != null && it.trashPurgeAt?.let { deadline -> deadline <= nowMs } == true }
            .forEach { item ->
                item.clearSensitiveValues()
                deleteTrashed(item.id, item.revision)
            }
    }

    private suspend fun select(
        predicate: (VaultItem) -> Boolean,
    ): List<VaultItem> = session.withUnlockedSession { key ->
        buildList {
            var after = ""
            while (true) {
                val rows = database.vaultBackupDao().getCredentialPage(after, 8)
                if (rows.isEmpty()) break
                rows.forEach { row ->
                    val item = try {
                        requireNotNull(readCurrent(CredentialId(row.id), key))
                    } catch (_: UnsupportedItemFormatException) {
                        return@forEach
                    }
                    if (predicate(item)) add(item) else item.clearSensitiveValues()
                }
                after = rows.last().id
            }
        }
    }

    private suspend fun mutate(
        id: CredentialId, change: suspend (VaultItem, ByteArray) -> VaultItem,
    ): VaultItem = session.withUnlockedSession { key ->
        database.useWriterConnection { connection ->
            connection.immediateTransaction {
                mutateUnlocked(id, key, change)
            }
        }
    }

    internal suspend fun mutateUnlocked(
        id: CredentialId, key: ByteArray, change: suspend (VaultItem, ByteArray) -> VaultItem,
    ): VaultItem {
        val typed = dao.state(id.value) != null
        val previous = requireNotNull(readCurrent(id, key))
        val next = change(previous, key).copy(revision = uuid(), updatedAt = now())
        val prior = if (typed) previous else previous.copy(revision = uuid())
        val history = encode(prior, key, ItemPurpose.HISTORY)
        dao.insert(ItemHistoryEntity(history.credentialId, history.revisionId, history.nonce, history.payload))
        dao.trimRevisions(id.value, maxRevisions)
        val state = encode(next, key, ItemPurpose.STATE)
        if (typed) {
            check(dao.update(state) == 1)
        } else {
            dao.insert(state)
            val anchor = requireNotNull(database.credentialDao().getById(id.value))
            check(database.credentialDao().update(anchor.copy(type = "pv6:item")) == 1)
        }
        val credentials = database.credentialDao()
        credentials.updateFolderAndCrossReference(id.value, next.folder?.value)
        credentials.replaceTagsForCredential(id.value, next.tags.map { it.value })
        return next
    }

    suspend fun applyBulk(
        revisions: Map<String, String>,
        operation: BulkOperation,
        checkSession: suspend () -> Unit = {},
    ) {
        session.withUnlockedSession { key ->
            database.useWriterConnection { connection ->
                connection.immediateTransaction {
                    checkSession()
                    val timestamp = Clock.System.now()
                    for ((id, revision) in revisions) {
                        var decrypted: VaultItem? = null
                        try {
                            mutateUnlocked(CredentialId(id), key) { prior, _ ->
                                decrypted = prior
                                check(prior.revision == revision) { "Stale item revision" }
                                check((prior.deletedAt != null) == (operation == BulkOperation.Restore))
                                when (operation) {
                                    is BulkOperation.Move -> prior.copy(folder = operation.folder?.let(::FolderId))
                                    is BulkOperation.AddTag -> prior.copy(tags = prior.tags + TagId(operation.tag))
                                    is BulkOperation.RemoveTag -> prior.copy(tags = prior.tags - TagId(operation.tag))
                                    BulkOperation.Trash -> prior.copy(
                                        deletedAt = timestamp.toEpochMilliseconds(),
                                        trashPurgeAt = (timestamp + 30.days).toEpochMilliseconds(),
                                    )
                                    BulkOperation.Restore -> prior.copy(deletedAt = null, trashPurgeAt = null)
                                }
                            }
                        } finally {
                            decrypted?.clearSensitiveValues()
                        }
                    }
                }
            }
        }
    }

    suspend fun bulkMove(ids: Set<CredentialId>, folder: FolderId?) =
        bulkEdit(ids) { it.copy(folder = folder) }

    suspend fun bulkTag(ids: Set<CredentialId>, tags: Set<TagId>) =
        bulkEdit(ids) { it.copy(tags = it.tags + tags) }

    suspend fun bulkTrash(ids: Set<CredentialId>, purgeAt: Long) = bulkEdit(ids) {
        val deleted = now()
        require(purgeAt >= deleted)
        it.copy(deletedAt = deleted, trashPurgeAt = purgeAt)
    }

    private suspend fun bulkEdit(ids: Set<CredentialId>, change: (VaultItem) -> VaultItem) =
        session.withUnlockedSession { key ->
            database.useWriterConnection { connection ->
                connection.immediateTransaction {
                    for (id in ids) {
                        mutateUnlocked(id, key) { prior, _ ->
                            check(prior.deletedAt == null)
                            change(prior)
                        }.clearSensitiveValues()
                    }
                }
            }
        }

    /** Authenticating each row releases its plaintext before advancing the staging cursor. */
    internal suspend fun verifyAll() = session.withUnlockedSession { key ->
        var after = ""
        while (true) {
            val page = database.vaultBackupDao().getCredentialPage(after, 4)
            if (page.isEmpty()) break
            for (anchor in page) {
                val id = CredentialId(anchor.id)
                verifyReadable { requireNotNull(readCurrent(id, key)) }
                for (revision in dao.revisions(id.value)) {
                    val row = requireNotNull(dao.revision(id.value, revision))
                    val envelope = ItemStateEntity(row.credentialId, row.revisionId, row.nonce, row.payload)
                    verifyReadable { decode(envelope, key, ItemPurpose.HISTORY) }
                }
            }
            after = page.last().id
        }
    }

    private inline fun verifyReadable(read: () -> VaultItem) {
        try {
            read().clearSensitiveValues()
        } catch (_: UnsupportedItemFormatException) {
            // The authenticated envelope and owner survived staging; only this reader lacks the payload codec.
            return
        }
    }

    internal suspend fun readCurrent(id: CredentialId, key: ByteArray): VaultItem? {
        val anchor = database.credentialDao().getById(id.value) ?: return null
        val row = dao.state(id.value)
        check((row != null) == (anchor.type == "pv6:item")) { "Inconsistent item discriminator" }
        return if (row == null) {
            legacy.decryptCredential(anchor, key).projectLegacyItem(anchor.type)
        } else {
            val item = decode(row, key)
            // Folder and tag deletes can cascade while the encrypted item retains its historical links.
            item.copy(
                folder = item.folder?.takeIf { database.folderDao().exists(it.value) },
                tags = item.tags.filterTo(mutableSetOf()) { database.tagDao().exists(it.value) },
            )
        }
    }

    private suspend fun encode(item: VaultItem, key: ByteArray, purpose: ItemPurpose): ItemStateEntity {
        val bytes = ItemStateCodec.encode(item)
        try {
            val encrypted = cipher.encrypt(key, vaultId(), purpose, item.id.value, item.revision, bytes)
            return try {
                ItemStateEntity(
                    item.id.value, item.revision, encrypted.nonce.copyOf(), CryptoEnvelope.encode(encrypted),
                )
            } finally {
                encrypted.clear()
            }
        } finally {
            bytes.fill(0)
        }
    }

    private suspend fun decode(
        row: ItemStateEntity, key: ByteArray, purpose: ItemPurpose = ItemPurpose.STATE,
    ): VaultItem {
        val bytes = cipher.decrypt(key, vaultId(), purpose, row.credentialId, row.revisionId, row.nonce, row.payload)
        return try {
            ItemStateCodec.decode(bytes, row.credentialId, row.revisionId)
        } finally {
            bytes.fill(0)
        }
    }

    private suspend fun vaultId() = requireNotNull(database.vaultBackupDao().getVaultMetadata()).vaultId

    private fun VaultItem.anchor() = Credential(
        id = id, type = CredentialType.SecureNote, title = "", username = null, email = null, password = null,
        urls = emptyList(), notes = null, recoveryCodes = emptyList(), apiKeys = emptyList(), licenseKeys = emptyList(),
        customFields = emptyList(), folderId = folder, tagIds = tags, isFavorite = false,
        attachments = emptyList(), passwordHistory = emptyList(), createdAt = Instant.fromEpochMilliseconds(createdAt),
        updatedAt = Instant.fromEpochMilliseconds(updatedAt), lastUsedAt = null,
    )

    private fun uuid() = Uuid.random().toString()
    private fun now() = Clock.System.now().toEpochMilliseconds()
}
