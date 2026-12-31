package com.passvault.core.database.item

import androidx.room.PooledConnection
import androidx.room.immediateTransaction
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.entity.ItemStateEntity
import com.passvault.core.database.repository.CredentialRoutingIntegrityException
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.TagId

/** Authenticated projection. IDs, revision and trash fields are also indexed locally for bounded SQLite reads. */
data class VaultItemSummary(
    val id: CredentialId,
    val revision: String,
    val type: VaultItemType,
    val title: String,
    val folder: FolderId?,
    val tags: Set<TagId>,
    val favorite: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val lastUsedAt: Long?,
    val expiresAt: Long?,
    val deletedAt: Long?,
    val trashPurgeAt: Long?,
) {
    override fun toString() = "VaultItemSummary([REDACTED])"
}

data class VaultItemSummaryPage(
    val items: List<VaultItemSummary>,
    val nextCursor: String?,
)

/** Rebuildable local index. A restore or rekey invalidates projections through SQLite triggers. */
internal class TypedItemSummaryIndex(private val database: VaultDatabase, private val cipher: ItemEnvelopeCipher) {
    suspend fun initialize() = database.useWriterConnection { writer ->
        writer.immediateTransaction {
            val exists = usePrepared(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'typed_item_summary_index'",
            ) { it.step() }
            if (!exists) createIndex()
        }
    }

    private suspend fun PooledConnection.execSQL(sql: String) {
        usePrepared(sql) { it.step() }
    }

    private suspend fun PooledConnection.createIndex() {
        execSQL(
            """CREATE TABLE typed_item_summary_index (
                credential_id TEXT PRIMARY KEY NOT NULL REFERENCES item_state(credential_id) ON DELETE CASCADE,
                deleted_at INTEGER, purge_at INTEGER, nonce BLOB, summary BLOB
            )""",
        )
        execSQL("CREATE INDEX typed_item_trash ON typed_item_summary_index(credential_id) WHERE deleted_at IS NOT NULL")
        execSQL("CREATE INDEX typed_item_pending ON typed_item_summary_index(credential_id) WHERE summary IS NULL")
        execSQL("INSERT OR IGNORE INTO typed_item_summary_index(credential_id) SELECT credential_id FROM item_state")
        execSQL(
            """CREATE TRIGGER typed_item_summary_insert AFTER INSERT ON item_state BEGIN
               INSERT INTO typed_item_summary_index(credential_id) VALUES (new.credential_id)
               ON CONFLICT(credential_id) DO UPDATE SET
               deleted_at = NULL, purge_at = NULL, nonce = NULL, summary = NULL; END""",
        )
        execSQL(
            """CREATE TRIGGER typed_item_summary_update AFTER UPDATE ON item_state BEGIN
               INSERT INTO typed_item_summary_index(credential_id) VALUES (new.credential_id)
               ON CONFLICT(credential_id) DO UPDATE SET
               deleted_at = NULL, purge_at = NULL, nonce = NULL, summary = NULL; END""",
        )
    }

    suspend fun pending(): List<ItemStateEntity> = database.useReaderConnection { reader ->
        reader.usePrepared(
            """SELECT s.credential_id, s.revision_id, s.nonce, s.payload
               FROM typed_item_summary_index i JOIN item_state s USING (credential_id)
               WHERE i.summary IS NULL ORDER BY i.credential_id LIMIT 16""",
        ) { row -> buildList {
            while (row.step()) add(ItemStateEntity(row.getText(0), row.getText(1), row.getBlob(2), row.getBlob(3)))
        } }
    }

    suspend fun put(item: VaultItem, key: ByteArray, vault: String) {
        val plain = encodeItemCbor {
            array(11)
            integer(item.body.type.wireId.toLong())
            secret(item.title)
            optional(item.folder) { text(it.value) }
            list(item.tags.sortedBy { it.value }) { text(it.value) }
            bool(item.favorite)
            integer(item.createdAt)
            integer(item.updatedAt)
            optional(item.lastUsedAt, ::integer)
            optional(item.expiresAt, ::integer)
            optional(item.deletedAt, ::integer)
            optional(item.trashPurgeAt, ::integer)
        }
        try {
            val encrypted = cipher.encrypt(key, vault, ItemPurpose.SUMMARY, item.id.value, item.revision, plain)
            try {
                update(
                    item.id.value, item.deletedAt, item.trashPurgeAt, encrypted.nonce, CryptoEnvelope.encode(encrypted),
                )
            } finally {
                encrypted.clear()
            }
        } finally {
            plain.fill(0)
        }
    }

    suspend fun markUnsupported(id: String) = update(id, null, null, byteArrayOf(), byteArrayOf())

    private suspend fun update(id: String, deletedAt: Long?, purgeAt: Long?, nonce: ByteArray, summary: ByteArray) =
        database.useWriterConnection { writer ->
            writer.usePrepared(
                """UPDATE typed_item_summary_index SET deleted_at = ?, purge_at = ?, nonce = ?, summary = ?
                   WHERE credential_id = ?""",
            ) {
                if (deletedAt == null) it.bindNull(1) else it.bindLong(1, deletedAt)
                if (purgeAt == null) it.bindNull(2) else it.bindLong(2, purgeAt)
                it.bindBlob(3, nonce)
                it.bindBlob(4, summary)
                it.bindText(5, id)
                it.step()
            }
            Unit
        }

    @Suppress("LongParameterList")
    suspend fun page(
        after: String, limit: Int, trash: Boolean, key: ByteArray, vault: String, purgeBefore: Long? = null,
    ): VaultItemSummaryPage {
        val filter = if (trash) "i.deleted_at IS NOT NULL" else "i.deleted_at IS NULL"
        val expiration = if (purgeBefore == null) "" else "AND i.purge_at <= ?"
        val rows = database.useReaderConnection { reader ->
            reader.usePrepared(
                """SELECT i.credential_id, s.revision_id, i.nonce, i.summary,
                          i.deleted_at, i.purge_at, c.type, c.folder_id
                   FROM typed_item_summary_index i JOIN item_state s USING (credential_id)
                   JOIN credential_records c ON c.id = i.credential_id
                   WHERE $filter AND i.credential_id > ? AND length(i.summary) > 0 $expiration
                   ORDER BY i.credential_id LIMIT ?""",
            ) { row ->
                row.bindText(1, after)
                if (purgeBefore != null) row.bindLong(2, purgeBefore)
                row.bindLong(if (purgeBefore == null) 2 else 3, limit.toLong())
                buildList {
                    while (row.step()) {
                        if (row.getText(6) != "pv6:item") throw CredentialRoutingIntegrityException()
                        add(
                            IndexedSummary(
                                row.getText(0), row.getText(1), row.getBlob(2), row.getBlob(3),
                                if (row.isNull(4)) null else row.getLong(4),
                                if (row.isNull(5)) null else row.getLong(5),
                                if (row.isNull(7)) null else row.getText(7),
                            ),
                        )
                    }
                }
            }
        }
        val summaries = rows.map { read(it, key, vault) }
        val liveTags = summaries.flatMap { it.tags }.map { it.value }.distinct()
            .chunked(900).flatMap { database.tagDao().existingIds(it) }.toSet()
        val missingFolders = summaries.zip(rows).mapNotNull { (summary, row) ->
            summary.folder?.value?.takeIf { row.folder == null }
        }.distinct()
        if (missingFolders.isNotEmpty() && database.folderDao().existingIds(missingFolders).isNotEmpty()) {
            throw CredentialRoutingIntegrityException()
        }
        val effective = summaries.zip(rows).map { (summary, row) ->
            summary.copy(folder = row.folder?.let(::FolderId), tags = summary.tags.filterTo(mutableSetOf()) {
                it.value in liveTags
            })
        }
        return VaultItemSummaryPage(effective, rows.lastOrNull()?.id.takeIf { rows.size == limit })
    }

    private class IndexedSummary(
        val id: String, val revision: String, val nonce: ByteArray, val summary: ByteArray,
        val deletedAt: Long?, val purgeAt: Long?, val folder: String?,
    )

    private suspend fun read(row: IndexedSummary, key: ByteArray, vault: String): VaultItemSummary {
        val plain = cipher.decrypt(key, vault, ItemPurpose.SUMMARY, row.id, row.revision, row.nonce, row.summary)
        val reader = ItemReader(plain)
        try {
            return with(reader) {
                array(11)
                val type = requireNotNull(VaultItemType.fromWireId(int()))
                val title = secret()
                val item = VaultItemSummary(
                    CredentialId(row.id), row.revision, type, try { title.toStringUnsafe() } finally { title.clear() },
                    optional { FolderId(text()) }, list { TagId(text()) }.toSet(), bool(), integer(), integer(),
                    optional(::integer), optional(::integer), optional(::integer), optional(::integer),
                )
                finish()
                val folderMismatch = row.folder != null && row.folder != item.folder?.value
                if (item.deletedAt != row.deletedAt || item.trashPurgeAt != row.purgeAt || folderMismatch) {
                    throw CredentialRoutingIntegrityException()
                }
                item
            }
        } finally {
            reader.clearOnFailure()
            plain.fill(0)
        }
    }

    suspend fun count(trash: Boolean): Int = database.useReaderConnection { reader ->
        val filter = if (trash) "IS NOT NULL" else "IS NULL"
        reader.usePrepared(
            "SELECT COUNT(*) FROM typed_item_summary_index WHERE deleted_at $filter AND length(summary) > 0",
        ) {
            check(it.step())
            it.getLong(0).toInt()
        }
    }
}
