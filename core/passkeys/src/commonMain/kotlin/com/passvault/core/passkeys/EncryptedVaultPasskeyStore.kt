package com.passvault.core.passkeys

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.PaddedPayload
import kotlin.coroutines.cancellation.CancellationException

/** A synchronous provider entry point on a worker thread. Hold one slot's unlocked session and
 * exclusive database transaction until block completes. Reject a locked or switched slot even for
 * empty reads. Roll back on failure. The VEK is borrowed only for the lifetime of the callback.
 */
interface PasskeyVaultStorage {
    fun <T> transaction(block: suspend (vek: ByteArray, rows: PasskeyVaultRows) -> T): T
}

interface PasskeyVaultRows {
    suspend fun all(): List<EncryptedPasskeyRow>
    suspend fun find(id: ByteArray): EncryptedPasskeyRow?
    suspend fun insert(row: EncryptedPasskeyRow)
    suspend fun replace(row: EncryptedPasskeyRow)
}

class EncryptedPasskeyRow(val id: ByteArray, val nonce: ByteArray, val ciphertext: ByteArray) {
    override fun toString() = "EncryptedPasskeyRow([redacted])"
}

class EncryptedVaultPasskeyStore(
    private val storage: PasskeyVaultStorage,
    private val crypto: CryptoEngine,
) : PasskeyStore {
    override fun byRp(rpId: String): List<PasskeyRecord> = unlocked { key, rows ->
        val collected = mutableListOf<PasskeyRecord>()
        var succeeded = false
        try {
            for (row in rows.all()) {
                val record = open(row, key).first
                if (record.rpId == rpId) collected.add(record) else record.clearSecrets()
            }
            succeeded = true
            collected
        } finally {
            if (!succeeded) collected.forEach(PasskeyRecord::clearSecrets)
        }
    }

    /** Authenticated, VEK-encrypted rows for logical backup. The caller owns the returned copies. */
    fun portableBackupRows(policy: PasskeyBackupExportPolicy): List<EncryptedPasskeyRow> = unlocked { key, rows ->
        buildList {
            for (row in rows.all()) {
                val record = open(row, key).first
                try {
                    if (policy.permits(record)) {
                        add(EncryptedPasskeyRow(row.id.copyOf(), row.nonce.copyOf(), row.ciphertext.copyOf()))
                    }
                } finally {
                    record.clearSecrets()
                }
            }
        }
    }

    override fun insert(record: PasskeyRecord, exclude: List<ByteArray>, checkGeneration: () -> Unit) =
        unlocked { key, rows ->
            checkGeneration()
            val publicKey = record.key.publicKey.encode()
            for (row in rows.all()) {
                val existing = open(row, key).first
                try {
                    check(!existing.id.contentEquals(record.id))
                    check(!existing.key.publicKey.encode().contentEquals(publicKey))
                    check(existing.rpId != record.rpId || exclude.none(existing.id::contentEquals))
                } finally {
                    existing.clearSecrets()
                }
            }
            rows.insert(seal(record, 0, key))
            checkGeneration()
        }

    override fun reserveHardwareCounter(record: PasskeyRecord): Long = unlocked { key, rows ->
        val row = checkNotNull(rows.find(record.id))
        val (saved, previous) = open(row, key)
        try {
            check(saved.id.contentEquals(record.id) && saved.rpId == record.rpId)
            check(saved.key.privateKey is SigningKey.Hardware && record.key.privateKey is SigningKey.Hardware)
            check(saved.key.privateKey.handle == record.key.privateKey.handle)
            check(saved.key.publicKey.encode().contentEquals(record.key.publicKey.encode()))
            val next = nextHardwareCounter(previous)
            rows.replace(seal(saved, next, key))
            next
        } finally {
            saved.clearSecrets()
        }
    }

    private fun <T> unlocked(block: suspend (ByteArray, PasskeyVaultRows) -> T): T = try {
        storage.transaction { vek, rows ->
            val key = crypto.deriveSubkey(vek, "passvault/passkey-source/v1").getOrThrow()
            try {
                block(key, rows)
            } finally {
                crypto.secureWipe(key)
            }
        }
    } catch (_: CancellationException) {
        throw CancellationException("Passkey operation cancelled")
    } catch (_: Exception) {
        throw IllegalStateException("Passkey storage unavailable")
    }

    private suspend fun seal(record: PasskeyRecord, counter: Long, key: ByteArray): EncryptedPasskeyRow {
        val material = when (val privateKey = record.key.privateKey) {
            is SigningKey.Hardware -> Cbor.Text(privateKey.handle)
            is SigningKey.Software -> Cbor.Bytes(privateKey.pkcs8)
        }
        val plain = DeterministicCbor.encode(Cbor.Array(listOf(
            Cbor.Integer(1), Cbor.Bytes(record.id), Cbor.Text(record.rpId), Cbor.Bytes(record.user),
            Cbor.Bytes(record.key.publicKey.encode()), material, flag(record.discoverable), flag(record.eligible),
            flag(record.backedUp), Cbor.Integer(counter.toULong()),
        )))
        return try {
            val encrypted = PaddedPayload.encrypt(crypto, plain, key, record.id, MAX_PLAIN).getOrThrow()
            EncryptedPasskeyRow(record.id.copyOf(), encrypted.nonce, encrypted.ciphertext)
        } finally {
            crypto.secureWipe(plain)
        }
    }

    private suspend fun open(row: EncryptedPasskeyRow, key: ByteArray): Pair<PasskeyRecord, Long> {
        require(row.id.size == 32 && row.nonce.size == 24 && row.ciphertext.size <= 65536 + 20)
        require(CryptoEnvelope.isPaddedPayload(row.ciphertext))
        val plain = PaddedPayload.decrypt(crypto, row.ciphertext, row.nonce, key, row.id, MAX_PLAIN).getOrThrow()
        return try {
            val f = (DeterministicCbor.decode(plain) as Cbor.Array).items
            require(f.size == 10 && f[0] == Cbor.Integer(1))
            val id = (f[1] as Cbor.Bytes).value
            require(id.contentEquals(row.id))
            val privateKey = when (val material = f[5]) {
                is Cbor.Text -> SigningKey.Hardware(material.value)
                is Cbor.Bytes -> SigningKey.Software(material.value)
                else -> error("Invalid key representation")
            }
            val counter = f[9] as Cbor.Integer
            require(!counter.negative && counter.argument <= UInt.MAX_VALUE.toULong())
            require(privateKey is SigningKey.Hardware || counter.argument == 0uL)
            PasskeyRecord(id, (f[2] as Cbor.Text).value, (f[3] as Cbor.Bytes).value,
                GeneratedKey(CosePublicKey.decode((f[4] as Cbor.Bytes).value), privateKey),
                boolean(f[6]), boolean(f[7]), boolean(f[8])) to counter.argument.toLong()
        } finally {
            crypto.secureWipe(plain)
        }
    }

    private fun flag(value: Boolean) = Cbor.Integer(if (value) 1 else 0)
    private fun boolean(value: Cbor): Boolean {
        require(value == flag(true) || value == flag(false))
        return value == flag(true)
    }

    private companion object {
        const val MAX_PLAIN = 65536 - 8
    }
}
