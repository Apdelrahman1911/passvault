package com.passvault.core.passkeys

import com.passvault.core.crypto.CryptoEngine

/** Logical per-credential envelope. The backup owner supplies a dedicated backup key. */
class PasskeyBackup(private val crypto: CryptoEngine, private val policy: PasskeyBackupExportPolicy) {
    private val aad = "PassVault/passkey-backup/v1".encodeToByteArray()

    suspend fun export(record: PasskeyRecord, backupKey: ByteArray): ByteArray? {
        if (!policy.permits(record)) return null
        val software = record.key.privateKey as SigningKey.Software
        val plaintext = DeterministicCbor.encode(Cbor.Array(listOf(
            Cbor.Bytes(record.id), Cbor.Text(record.rpId), Cbor.Bytes(record.user),
            Cbor.Bytes(record.key.publicKey.encode()), Cbor.Bytes(software.pkcs8),
            Cbor.Integer(if (record.discoverable) 1 else 0),
        )))
        return try {
            val encrypted = crypto.encrypt(plaintext, backupKey, aad).getOrThrow()
            DeterministicCbor.encode(Cbor.Array(listOf(
                Cbor.Integer(1), Cbor.Bytes(encrypted.nonce), Cbor.Bytes(encrypted.ciphertext),
            )))
        } finally {
            plaintext.fill(0)
        }
    }

    /** Insert through a vault transaction enforcing unique credential IDs and unique public key material. */
    suspend fun restore(envelope: ByteArray, backupKey: ByteArray, store: PasskeyStore, checkGeneration: () -> Unit) {
        require(policy.optedIn && policy.version == 1 && policy.encryptedAndAuthenticated)
        checkGeneration()
        val outer = (DeterministicCbor.decode(envelope) as Cbor.Array).items
        require(outer.size == 3 && outer[0] == Cbor.Integer(1))
        val plain = crypto.decrypt(outer.bytes(2), outer.bytes(1), backupKey, aad).getOrThrow()
        var record: PasskeyRecord? = null
        var keyBytes: ByteArray? = null
        var userBytes: ByteArray? = null
        try {
            val fields = (DeterministicCbor.decode(plain) as Cbor.Array).items
            require(fields.size == 6 && fields[5] in listOf(Cbor.Integer(0), Cbor.Integer(1)))
            keyBytes = fields.bytes(4)
            userBytes = fields.bytes(2)
            val key = GeneratedKey(CosePublicKey.decode(fields.bytes(3)), SigningKey.Software(keyBytes))
            require(PasskeySigner.validateSoftwareKey(key))
            record = PasskeyRecord(
                fields.bytes(0),
                (fields[1] as Cbor.Text).value,
                userBytes,
                key,
                fields[5] == Cbor.Integer(1),
                eligible = true,
                backedUp = true,
            )
            store.insert(record, emptyList(), checkGeneration)
        } finally {
            record?.clearSecrets()
            keyBytes?.fill(0)
            userBytes?.fill(0)
            plain.fill(0)
        }
    }

    private fun List<Cbor>.bytes(index: Int): ByteArray = (get(index) as Cbor.Bytes).value
}
