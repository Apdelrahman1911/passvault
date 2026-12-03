package com.passvault.core.database.backup

import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.database.dao.ItemEnvelopeDao
import com.passvault.core.database.entity.ItemHistoryEntity
import com.passvault.core.database.entity.ItemStateEntity
import com.passvault.core.database.entity.ItemTemplateEntity
import com.passvault.core.database.repository.requireRecordIdentifier
import okio.Buffer

/** Format-three extension inside the metadata transaction and the two-pass authenticated transcript. */
internal class VaultBackupV3Service(private val dao: ItemEnvelopeDao, provider: PortablePasskeyBackupAdapter?) {
    private val passkeys = PasskeyBackupRecords(provider)

    suspend fun write(
        writer: BackupV2Writer, order: BackupDatabaseTextOrder, anchors: Set<String>,
    ): PasskeyBackupCounts {
        val counts = listOf(dao.stateCount(), dao.historyCount(), dao.templateCount())
        validateCounts(counts, anchors)
        val manifest = Buffer()
        counts.forEach(manifest::writeInt)
        writer.writeRecord(BackupRecordType.ITEM_COUNTS, manifest.readByteArray())
        val emitted = IntArray(counts.size)
        order.emitSingleKeyPages(1, dao::states, ItemStateEntity::credentialId) {
            require(it.credentialId in anchors)
            writeRow(writer, BackupRecordType.STATE, it.credentialId, it.revisionId, it.nonce, it.payload)
            emitted[0]++
        }
        // Reinsert in retention order. Random revision UUIDs do not encode chronology.
        var after = 0L
        repeat(counts[1]) {
            val row = requireNotNull(dao.nextHistory(after))
            val history = row.value
            require(row.sequence > after && history.credentialId in anchors)
            writeRow(
                writer, BackupRecordType.HISTORY, history.credentialId, history.revisionId,
                history.nonce, history.payload,
            )
            after = row.sequence
            emitted[1]++
        }
        order.emitSingleKeyPages(1, dao::templates, ItemTemplateEntity::id) {
            writeRow(writer, BackupRecordType.TEMPLATE, it.id, it.revisionId, it.nonce, it.payload)
            emitted[2]++
        }
        require(emitted.toList() == counts)
        return passkeys.write(writer)
    }

    suspend fun read(reader: BackupV2Reader, anchors: Set<String>, insert: Boolean): PasskeyBackupCounts {
        val manifest = Buffer().write(reader.readRecord(BackupRecordType.ITEM_COUNTS, true).plaintext)
        val counts = List(3) { manifest.readInt() }
        require(manifest.exhausted())
        validateCounts(counts, anchors)
        val budget = RetainedIdentifierBudget(BackupLimits.MAX_RETAINED_IDENTIFIER_BYTES)
        counts.forEachIndexed { index, count ->
            val seen = mutableSetOf<Pair<String, String>>()
            val type = BackupRecordType.STATE + index
            repeat(count) {
                val row = Buffer().write(reader.readRecord(type, true).plaintext)
                val id = row.readId()
                val revision = row.readId()
                val nonce = row.readByteArray(NONCE_BYTES.toLong())
                val payload = row.readByteArray()
                validateEnvelope(nonce, payload)
                require(type == BackupRecordType.TEMPLATE || id in anchors)
                budget.retain(id, revision)
                require(seen.add(id to if (type == BackupRecordType.HISTORY) revision else ""))
                if (insert) when (type) {
                    BackupRecordType.STATE -> dao.insert(ItemStateEntity(id, revision, nonce, payload))
                    BackupRecordType.HISTORY -> dao.insert(ItemHistoryEntity(id, revision, nonce, payload))
                    BackupRecordType.TEMPLATE -> dao.insert(ItemTemplateEntity(id, revision, nonce, payload))
                }
            }
        }
        return passkeys.read(reader, insert)
    }

    private fun validateCounts(counts: List<Int>, anchors: Set<String>) {
        require(counts.all { it in 0..BackupLimits.MAX_ENTITY_COUNT })
        require(counts.sumOf { it.toLong() } <= BackupLimits.MAX_RETAINED_IDENTIFIER_COUNT)
        require(counts.first() == anchors.size)
    }

    private suspend fun writeRow(
        writer: BackupV2Writer,
        type: Int,
        id: String,
        revision: String,
        nonce: ByteArray,
        payload: ByteArray,
    ) {
        validateEnvelope(nonce, payload)
        val buffer = Buffer()
        for (key in listOf(id, revision)) {
            key.requireRecordIdentifier("Item identifier")
            val bytes = key.encodeToByteArray(throwOnInvalidSequence = true)
            require(bytes.size <= MAX_ID_BYTES)
            buffer.writeInt(bytes.size).write(bytes)
        }
        writer.writeRecord(type, buffer.write(nonce).write(payload).readByteArray())
    }

    private fun validateEnvelope(nonce: ByteArray, payload: ByteArray) {
        require(nonce.size == NONCE_BYTES && payload.size <= MAX_PAYLOAD_BYTES)
        require(CryptoEnvelope.isPaddedPayload(payload) && CryptoEnvelope.isSupportedPayload(payload))
    }

    private fun Buffer.readId(): String {
        val length = readInt()
        require(length in 1..MAX_ID_BYTES)
        return readByteArray(length.toLong()).decodeToString(throwOnInvalidSequence = true)
            .also { it.requireRecordIdentifier("Item identifier") }
    }

    private companion object {
        const val NONCE_BYTES = 24
        const val MAX_ID_BYTES = 1024
        const val MAX_PAYLOAD_BYTES = 2 * 1024 * 1024 + 20
    }
}
