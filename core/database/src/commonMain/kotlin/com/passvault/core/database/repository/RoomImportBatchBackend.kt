package com.passvault.core.database.repository

import androidx.room.PooledConnection
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import androidx.sqlite.SQLITE_DATA_BLOB
import androidx.sqlite.SQLITE_DATA_INTEGER
import androidx.sqlite.SQLITE_DATA_NULL
import androidx.sqlite.SQLITE_DATA_TEXT
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.Folder
import com.passvault.core.domain.model.Tag
import kotlinx.coroutines.currentCoroutineContext
import okio.HashingSink
import okio.blackholeSink
import okio.buffer
import okio.use

/** The caller owns the decrypted items and clears them after mapping its inventory. */
class RoomImportInventory(
    val revision: String, val items: List<VaultItem>, val folders: List<Folder>, val tags: List<Tag>,
) {
    override fun toString() = "RoomImportInventory([REDACTED])"
}

class RoomImportBatchBackend(
    private val database: VaultDatabase,
    private val session: VaultSessionManager,
    private val items: VaultItemRepository,
    private val folders: FolderRepositoryImpl,
    private val tags: TagRepositoryImpl,
) {
    suspend fun read(): RoomImportInventory {
        val live = mutableListOf<VaultItem>()
        var handedOff = false
        try {
            val inventory = session.withUnlockedSession { key ->
                database.useWriterConnection { writer ->
                    writer.immediateTransaction {
                        var after = ""
                        while (true) {
                            val page = database.vaultBackupDao().getCredentialPage(after, 8)
                            if (page.isEmpty()) break
                            for (row in page) {
                                val item = requireNotNull(items.readCurrent(CredentialId(row.id), key))
                                if (item.deletedAt == null) live += item else item.clearSensitiveValues()
                            }
                            after = page.last().id
                        }
                        RoomImportInventory(revision(writer), live, folders.listUnlocked(key), tags.listUnlocked(key))
                    }
                }
            }
            handedOff = true
            return inventory
        } finally {
            if (!handedOff) live.forEach(VaultItem::clearSensitiveValues)
        }
    }

    /** Folder creates are parent-first. All supplied IDs belong to the destination vault. */
    suspend fun publish(
        expected: String,
        folderCreates: List<Folder>,
        creates: List<VaultItem>,
        updates: List<VaultItem>,
    ) = session.withUnlockedSession { key ->
        database.useWriterConnection { writer ->
            writer.immediateTransaction {
                check(expected == revision(writer)) { "Import inventory changed" }
                for (folder in folderCreates) {
                    check(!database.folderDao().exists(folder.id.value))
                    folders.saveUnlocked(folder, key)
                }
                val seen = mutableSetOf<CredentialId>()
                for (item in creates) {
                    check(seen.add(item.id))
                    item.id.value.requireRecordIdentifier("Credential ID")
                    items.createUnlocked(item, item.id, key)
                }
                for (item in updates) {
                    check(seen.add(item.id))
                    items.mutateUnlocked(item.id, key) { prior, _ ->
                        check(prior.deletedAt == null)
                        item.copy(
                            createdAt = prior.createdAt, attachments = prior.attachments, tags = prior.tags,
                            lastUsedAt = prior.lastUsedAt, expiresAt = item.expiresAt ?: prior.expiresAt,
                            deletedAt = null, trashPurgeAt = null,
                        )
                    }
                }
            }
        }
    }

    private suspend fun revision(writer: PooledConnection): String {
        val sessionId = checkNotNull(currentCoroutineContext()[CredentialSessionData]).importSessionId
        val hash = HashingSink.sha256(blackholeSink())
        hash.buffer().use { sink ->
            for (table in INVENTORY_TABLES) {
                writer.usePrepared("SELECT * FROM $table ORDER BY rowid") { row ->
                    while (row.step()) {
                        sink.writeByte(1)
                        for (index in 0 until row.getColumnCount()) {
                            val type = row.getColumnType(index)
                            sink.writeByte(type)
                            when (type) {
                                SQLITE_DATA_INTEGER -> sink.writeLong(row.getLong(index))
                                SQLITE_DATA_TEXT, SQLITE_DATA_BLOB -> {
                                    val value = if (type == SQLITE_DATA_BLOB) row.getBlob(index)
                                        else row.getText(index).encodeToByteArray()
                                    sink.writeInt(value.size)
                                    sink.write(value)
                                }
                                SQLITE_DATA_NULL -> Unit
                                else -> error("Invalid inventory column type")
                            }
                        }
                    }
                    sink.writeByte(0)
                }
            }
        }
        return sessionId + "/" + hash.hash.hex()
    }

    private companion object {
        val INVENTORY_TABLES = listOf(
            "credential_records", "item_state", "folder_records", "tag_records",
            "credential_tag_cross_ref", "credential_folder_cross_ref", "attachment_records", "password_history_records",
        )
    }
}
