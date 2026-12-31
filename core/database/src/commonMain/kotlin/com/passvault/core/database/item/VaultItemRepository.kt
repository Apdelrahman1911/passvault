@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.core.database.item

import androidx.room.immediateTransaction
import androidx.room.deferredTransaction
import androidx.room.useReaderConnection
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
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
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.AttachmentMetadata
import com.passvault.core.domain.model.Credential
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialSummary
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
    private val crypto: CryptoEngine,
    private val legacy: CredentialRepositoryImpl,
    private val attachmentLifecycle: AttachmentLifecycleManager,
    private val maxRevisions: Int = 20,
    private val clock: Clock = Clock.System,
) {
    private val cipher = ItemEnvelopeCipher(crypto)
    private val dao = database.itemEnvelopeDao()
    private val summaryIndex = TypedItemSummaryIndex(database, cipher)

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
        insertState(fresh, key)
        return fresh
    }

    suspend fun listAttachments(
        id: CredentialId,
        requireCurrent: suspend () -> Unit = {},
    ): List<AttachmentMetadata> = session.withUnlockedSession { key ->
        requireCurrent()
        legacy.listAttachmentsUnlocked(id, key)
    }

    suspend fun syncSnapshot(requireCurrent: suspend () -> Unit): Map<String, String> =
        session.withUnlockedSession { key ->
            requireCurrent()
            database.useReaderConnection { connection ->
                connection.deferredTransaction { syncRecords(key) }
            }
        }

    suspend fun readSyncCheckpoint(requireCurrent: suspend () -> Unit): ByteArray? =
        session.withUnlockedSession { key ->
            requireCurrent()
            database.useReaderConnection { connection ->
                connection.deferredTransaction {
                    SyncCheckpointTable.read(connection, crypto, key)
                }
            }
        }

    suspend fun writeSyncCheckpoint(
        checkpointBytes: ByteArray,
        requireCurrent: suspend () -> Unit,
    ) = session.withUnlockedSession { key ->
        requireCurrent()
        database.useWriterConnection { connection ->
            connection.immediateTransaction {
                SyncCheckpointTable.write(connection, crypto, key, checkpointBytes)
                requireCurrent()
            }
        }
    }

    suspend fun applySyncSnapshot(
        expected: Map<String, String>,
        replacement: Map<String, String>,
        checkpointBytes: ByteArray? = null,
        requireCurrent: suspend () -> Unit,
    ): Boolean = session.withUnlockedSession { key ->
        requireCurrent()
        database.useWriterConnection { connection ->
            connection.immediateTransaction {
                if (syncRecords(key) != expected) return@immediateTransaction false
                (expected.keys - replacement.keys).forEach { id ->
                    updateFromSync(CredentialId(id), key, null)
                }
                replacement.forEach { (id, encoded) ->
                    if (expected[id] != encoded) applySyncRecord(id, encoded, key)
                }
                if (checkpointBytes != null) {
                    SyncCheckpointTable.write(connection, crypto, key, checkpointBytes)
                }
                requireCurrent()
                true
            }
        }
    }

    private suspend fun syncRecords(key: ByteArray): Map<String, String> = buildMap {
        var after = ""
        while (true) {
            val rows = database.vaultBackupDao().getCredentialPage(after, 8)
            if (rows.isEmpty()) break
            for (row in rows) {
                val item = try {
                    requireNotNull(readCurrent(CredentialId(row.id), key))
                } catch (_: UnsupportedItemFormatException) {
                    continue
                }
                try {
                    val syncable = item.deletedAt == null &&
                        item.body.type != VaultItemType.ENCRYPTED_FILE &&
                        SYNC_ID.matches(row.id)
                    if (syncable) {
                        val bytes = ItemStateCodec.encode(item.copy(
                            id = syncPlaceholder, revision = SYNC_REVISION, folder = null, tags = emptySet(),
                            attachments = emptyList(), createdAt = 0, updatedAt = 0, lastUsedAt = null,
                        ))
                        try {
                            put(row.id, bytes.toByteString().base64())
                        } finally {
                            bytes.fill(0)
                        }
                    }
                } finally {
                    item.clearSensitiveValues()
                }
            }
            after = rows.last().id
        }
    }

    private suspend fun applySyncRecord(id: String, encoded: String, key: ByteArray) {
        require(SYNC_ID.matches(id))
        require(encoded.length <= MAX_SYNC_RECORD)
        val bytes = requireNotNull(encoded.decodeBase64()).toByteArray()
        val item = try {
            ItemStateCodec.decode(bytes, syncPlaceholder.value, SYNC_REVISION).copy(id = CredentialId(id))
        } finally {
            bytes.fill(0)
        }
        try {
            require(
                item.body.type != VaultItemType.ENCRYPTED_FILE &&
                    item.deletedAt == null &&
                    item.trashPurgeAt == null,
            )
            require(item.attachments.isEmpty() && item.folder == null && item.tags.isEmpty())
            if (database.credentialDao().getById(id) == null) {
                createUnlocked(item, item.id, key).clearSensitiveValues()
            } else {
                updateFromSync(item.id, key, item)
            }
        } finally {
            item.clearSensitiveValues()
        }
    }

    private suspend fun updateFromSync(id: CredentialId, key: ByteArray, item: VaultItem?) {
        var previous: VaultItem? = null
        try {
            mutateUnlocked(id, key) { prior, _ ->
                previous = prior
                require(prior.body.type != VaultItemType.ENCRYPTED_FILE)
                if (item == null) {
                    val whenDeleted = clock.now()
                    prior.copy(
                        deletedAt = whenDeleted.toEpochMilliseconds(),
                        trashPurgeAt = (whenDeleted + 30.days).toEpochMilliseconds(),
                    )
                } else {
                    item.copy(
                        createdAt = prior.createdAt, folder = prior.folder, tags = prior.tags,
                        attachments = prior.attachments, lastUsedAt = prior.lastUsedAt,
                    )
                }
            }.clearSensitiveValues()
        } finally {
            previous?.clearSensitiveValues()
        }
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
    suspend fun trash(): List<VaultItem> = session.withUnlockedSession { key ->
        val vault = awaitSummaryIndex(key)
        buildList {
            var after = ""
            do {
                val page = summaryIndex.page(after, SUMMARY_PAGE_LIMIT, true, key, vault)
                val rows = dao.statesById(page.items.map { it.id.value }).associateBy { it.credentialId }
                for (summary in page.items) {
                    val item = decode(rows.getValue(summary.id.value), key, vault = vault)
                    if (item.deletedAt != summary.deletedAt || item.trashPurgeAt != summary.trashPurgeAt) {
                        item.clearSensitiveValues()
                        error("Inconsistent item trash metadata")
                    }
                    add(item.copy(folder = summary.folder, tags = summary.tags))
                }
                after = page.nextCursor ?: break
            } while (true)
        }
    }

    /** Active typed items only. Use [listLegacySummariesPage] to hydrate legacy credentials. */
    suspend fun listSummariesPage(after: String = "", limit: Int = 32): VaultItemSummaryPage =
        summaryPage(after, limit, trash = false)

    suspend fun listTrashSummariesPage(after: String = "", limit: Int = 32): VaultItemSummaryPage =
        summaryPage(after, limit, trash = true)

    suspend fun listLegacySummariesPage(after: String = "", limit: Int = 32): List<CredentialSummary.Decrypted> =
        session.withUnlockedSession { key ->
            require(limit in 1..SUMMARY_PAGE_LIMIT)
            val credentials = database.credentialDao()
            val rows = credentials.legacySummaryPage(after, limit)
            val tags = credentials.getTagCrossRefsForCredentials(rows.map { it.id }).groupBy { it.credentialId }
            val vault = vaultId()
            rows.map { row ->
                legacy.decryptSummary(row, key, tags[row.id].orEmpty().mapTo(mutableSetOf()) { TagId(it.tagId) }, vault)
            }
        }

    suspend fun countActive(): Int = session.withUnlockedSession { key ->
        awaitSummaryIndex(key)
        summaryIndex.count(trash = false) + database.credentialDao().countLegacy()
    }

    suspend fun countTrash(): Int = session.withUnlockedSession { key ->
        awaitSummaryIndex(key)
        summaryIndex.count(trash = true)
    }

    private suspend fun summaryPage(after: String, limit: Int, trash: Boolean) = session.withUnlockedSession { key ->
        require(limit in 1..SUMMARY_PAGE_LIMIT)
        val vault = awaitSummaryIndex(key)
        summaryIndex.page(after, limit, trash, key, vault)
    }

    private suspend fun awaitSummaryIndex(key: ByteArray): String {
        summaryIndex.initialize()
        val vault = vaultId()
        while (true) {
            val batch = summaryIndex.pending()
            if (batch.isEmpty()) return vault
            database.useWriterConnection { connection ->
                connection.immediateTransaction {
                    for (row in batch) {
                        try {
                            val item = decode(row, key, vault = vault)
                            try {
                                summaryIndex.put(item, key, vault)
                            } finally {
                                item.clearSensitiveValues()
                            }
                        } catch (_: UnsupportedItemFormatException) {
                            summaryIndex.markUnsupported(row.credentialId)
                        }
                    }
                }
            }
        }
    }

    private suspend fun insertState(item: VaultItem, key: ByteArray) {
        summaryIndex.initialize()
        dao.insert(encode(item, key, ItemPurpose.STATE))
        summaryIndex.put(item, key, vaultId())
    }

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

    suspend fun restoreRevision(id: CredentialId, revision: String): VaultItem = mutate(id) { previous, key ->
        val row = requireNotNull(dao.revision(id.value, revision))
        val restored = decode(
            ItemStateEntity(row.credentialId, row.revisionId, row.nonce, row.payload),
            key,
            ItemPurpose.HISTORY,
        )
        val folder = restored.folder?.takeIf { database.folderDao().exists(it.value) }
        val existingTags = restored.tags.filter { database.tagDao().exists(it.value) }.toSet()
        restored.copy(
            createdAt = previous.createdAt,
            folder = folder,
            tags = existingTags,
            attachments = previous.attachments,
            deletedAt = null,
            trashPurgeAt = null,
        )
    }

    suspend fun clearHistory(id: CredentialId) = session.withUnlockedSession {
        database.useWriterConnection { connection ->
            connection.immediateTransaction {
                dao.clearRevisions(id.value)
                database.passwordHistoryDao().clear(id.value)
            }
        }
    }

    suspend fun duplicateItem(id: CredentialId, target: VaultItemRepository = this): VaultItem {
        val from = attachmentLifecycle as? AttachmentRepositoryImpl
        val to = target.attachmentLifecycle as? AttachmentRepositoryImpl
        suspend fun copy(): VaultItem = session.withUnlockedSession { sourceKey ->
            val source = requireNotNull(readCurrent(id, sourceKey))
            var succeeded = false
            try {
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
                        target.insertState(item, targetKey)
                        item
                    }
                }
                val result = if (session === target.session) {
                    insert(sourceKey)
                } else {
                    target.session.withUnlockedSession(::insert)
                }
                succeeded = true
                result
            } finally {
                if (!succeeded) source.clearSensitiveValues()
            }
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
        val anchor = legacy.encryptCredential(item.anchor(), key, now, null, storageType = "pv6:item")
        check(!database.credentialDao().exists(item.id.value))
        database.credentialDao().updateCredentialWithTagsAndHistory(
            anchor, item.tags.map { it.value }, null,
        )
    }

    suspend fun permanentlyDelete(id: CredentialId) {
        deleteTrashed(id, expectedRevision = null)
    }

    private suspend fun deleteTrashed(id: CredentialId, expectedRevision: String?): Boolean =
        deleteTrashedItem(
            id = id,
            expectedRevision = expectedRevision,
            context = TrashDeleteContext(session, database, attachmentLifecycle),
            decodeState = { row, key -> decode(row, key) },
        )

    suspend fun purgeExpiredTrash(nowMs: Long) {
        var after = ""
        do {
            val page = session.withUnlockedSession { key ->
                val vault = awaitSummaryIndex(key)
                summaryIndex.page(after, SUMMARY_PAGE_LIMIT, true, key, vault, purgeBefore = nowMs)
            }
            for (item in page.items) deleteTrashed(item.id, item.revision)
            after = page.nextCursor ?: break
        } while (true)
    }

    /** Permanently deletes every trashed item and returns the number of items removed. */
    suspend fun emptyTrash(): Int {
        var removed = 0
        var after = ""
        do {
            val page = session.withUnlockedSession { key ->
                val vault = awaitSummaryIndex(key)
                summaryIndex.page(after, SUMMARY_PAGE_LIMIT, true, key, vault)
            }
            for (item in page.items) {
                if (deleteTrashed(item.id, item.revision)) removed++
            }
            after = page.nextCursor ?: break
        } while (true)
        return removed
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
        summaryIndex.initialize()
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
        summaryIndex.put(next, key, vaultId())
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
                    val timestamp = clock.now()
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
        verifyAllItems(database, { readCurrent(it, key) }) { row ->
            decode(row, key, ItemPurpose.HISTORY)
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
            val effectiveFolder = item.folder?.takeIf { database.folderDao().exists(it.value) }
            if (effectiveFolder?.value != anchor.folderId) {
                item.clearSensitiveValues()
                error("Inconsistent item folder")
            }
            // Folder and tag deletes can cascade while the encrypted item retains its historical links.
            item.copy(
                folder = effectiveFolder,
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
        row: ItemStateEntity, key: ByteArray, purpose: ItemPurpose = ItemPurpose.STATE, vault: String? = null,
    ): VaultItem {
        val bytes = cipher.decrypt(
            key, vault ?: vaultId(), purpose, row.credentialId, row.revisionId, row.nonce, row.payload,
        )
        return try {
            ItemStateCodec.decode(bytes, row.credentialId, row.revisionId)
        } finally {
            bytes.fill(0)
        }
    }

    private suspend fun vaultId() = requireNotNull(database.vaultBackupDao().getVaultMetadata()).vaultId
    private fun uuid() = Uuid.random().toString()
    private fun now() = clock.now().toEpochMilliseconds()

    private companion object {
        const val SUMMARY_PAGE_LIMIT = 128
    }
}

private fun VaultItem.anchor() = Credential(
    id = id, type = CredentialType.SecureNote, title = "", username = null, email = null, password = null,
    urls = emptyList(), notes = null, recoveryCodes = emptyList(), apiKeys = emptyList(), licenseKeys = emptyList(),
    customFields = emptyList(), folderId = folder, tagIds = tags, isFavorite = false,
    attachments = emptyList(), passwordHistory = emptyList(), createdAt = Instant.fromEpochMilliseconds(createdAt),
    updatedAt = Instant.fromEpochMilliseconds(updatedAt), lastUsedAt = null,
)

private inline fun verifyReadable(read: () -> VaultItem) {
    try {
        read().clearSensitiveValues()
    } catch (_: UnsupportedItemFormatException) {
        // The authenticated envelope and owner survived staging; only this reader lacks the payload codec.
        return
    }
}

private class TrashDeleteContext(
    val session: VaultSessionManager,
    val database: VaultDatabase,
    val attachmentLifecycle: AttachmentLifecycleManager,
)

private suspend fun verifyAllItems(
    database: VaultDatabase,
    readCurrent: suspend (CredentialId) -> VaultItem?,
    decodeHistory: suspend (ItemStateEntity) -> VaultItem,
) {
    val dao = database.itemEnvelopeDao()
    var after = ""
    while (true) {
        val page = database.vaultBackupDao().getCredentialPage(after, 4)
        if (page.isEmpty()) break
        for (anchor in page) {
            val id = CredentialId(anchor.id)
            verifyReadable { requireNotNull(readCurrent(id)) }
            for (revision in dao.revisions(id.value)) {
                val row = requireNotNull(dao.revision(id.value, revision))
                val envelope = ItemStateEntity(row.credentialId, row.revisionId, row.nonce, row.payload)
                verifyReadable { decodeHistory(envelope) }
            }
        }
        after = page.last().id
    }
}

private suspend fun deleteTrashedItem(
    id: CredentialId,
    expectedRevision: String?,
    context: TrashDeleteContext,
    decodeState: suspend (ItemStateEntity, ByteArray) -> VaultItem,
): Boolean {
    val dao = context.database.itemEnvelopeDao()
    val stateRow = context.session.withUnlockedSession { dao.state(id.value) }
    val revision = if (stateRow == null) {
        check(expectedRevision != null) { "Item state missing" }
        null
    } else {
        context.session.withUnlockedSession { key ->
            val item = decodeState(stateRow, key)
            try {
                if (expectedRevision != null && (item.deletedAt == null || expectedRevision != item.revision)) {
                    null
                } else {
                    check(item.deletedAt != null && (expectedRevision == null || expectedRevision == item.revision))
                    item.revision
                }
            } finally {
                item.clearSensitiveValues()
            }
        }
    }
    var deleted = false
    if (revision != null) {
        context.attachmentLifecycle.deleteCredentialAndAttachments(id.value, context.session) {
            context.database.useWriterConnection { connection ->
                connection.immediateTransaction {
                    val currentRevision = dao.state(id.value)?.revisionId
                    if (expectedRevision == null || currentRevision == revision) {
                        check(currentRevision == revision)
                        if (context.attachmentLifecycle === DatabaseOnlyAttachmentLifecycleManager) {
                            val attachments = context.database.attachmentDao().getByCredential(id.value)
                            check(attachments.none { it.referencesManagedObject() })
                        }
                        context.database.credentialDao().deleteCredentialAndRefreshCount(id.value)
                        deleted = true
                    }
                }
            }
        }
    }
    return deleted
}

private const val SYNC_REVISION = "sync-item-v1"
private const val MAX_SYNC_RECORD = 2 * 1024 * 1024
private val syncPlaceholder = CredentialId("00000000-0000-0000-0000-000000000000")

private val SYNC_ID = Regex("[A-Za-z0-9_-]{1,128}")
