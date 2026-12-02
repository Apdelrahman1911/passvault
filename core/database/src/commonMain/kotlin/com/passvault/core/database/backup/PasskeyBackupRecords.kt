package com.passvault.core.database.backup

import com.passvault.core.crypto.CryptoEnvelope
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString

internal class PasskeyBackupRecords(private val provider: PortablePasskeyBackupAdapter?) {
    suspend fun write(writer: BackupV2Writer): PasskeyBackupCounts {
        val counts = provider?.counts() ?: PasskeyBackupCounts()
        val bytes = Buffer().writeInt(counts.eligibleSoftware).writeInt(counts.skippedDeviceBound)
            .writeInt(counts.skippedByPolicy).readByteArray()
        writer.writeRecord(BackupRecordType.PASSKEY_COUNTS, bytes)
        val seen = mutableSetOf<ByteString>()
        if (counts.eligibleSoftware > 0) requireNotNull(provider).forEachEligibleSoftwareRecord { record ->
            require(seen.size < counts.eligibleSoftware)
            validate(record, seen)
            writer.writeRecord(
                BackupRecordType.PORTABLE_PASSKEY,
                Buffer().write(record.credentialId).write(record.nonce).write(record.encryptedSoftwareCredential)
                    .readByteArray(),
            )
        }
        require(seen.size == counts.eligibleSoftware)
        return counts
    }

    suspend fun read(reader: BackupV2Reader, insert: Boolean): PasskeyBackupCounts {
        val manifest = Buffer().write(reader.readRecord(BackupRecordType.PASSKEY_COUNTS, true).plaintext)
        val counts = PasskeyBackupCounts(manifest.readInt(), manifest.readInt(), manifest.readInt())
        require(manifest.exhausted())
        val seen = mutableSetOf<ByteString>()
        repeat(counts.eligibleSoftware) {
            val row = Buffer().write(reader.readRecord(BackupRecordType.PORTABLE_PASSKEY, true).plaintext)
            val record = PortableSoftwarePasskey(
                row.readByteArray(ID_BYTES.toLong()), row.readByteArray(NONCE_BYTES.toLong()), row.readByteArray(),
            )
            validate(record, seen)
            if (insert) {
                requireNotNull(provider) { "A software passkey provider is required" }.insertPortableRecord(record)
            }
        }
        return counts
    }

    private fun validate(record: PortableSoftwarePasskey, seen: MutableSet<ByteString>) {
        require(record.credentialId.size == ID_BYTES && record.nonce.size == NONCE_BYTES)
        require(record.encryptedSoftwareCredential.size <= MAX_PAYLOAD_BYTES)
        require(CryptoEnvelope.isPaddedPayload(record.encryptedSoftwareCredential))
        require(CryptoEnvelope.isSupportedPayload(record.encryptedSoftwareCredential))
        require(seen.add(record.credentialId.toByteString()))
    }

    companion object {
        private const val ID_BYTES = 32
        private const val NONCE_BYTES = 24
        private const val MAX_PAYLOAD_BYTES = 64 * 1024 + 20
        const val MAX_RECORD_BYTES = ID_BYTES + NONCE_BYTES + MAX_PAYLOAD_BYTES
    }
}
