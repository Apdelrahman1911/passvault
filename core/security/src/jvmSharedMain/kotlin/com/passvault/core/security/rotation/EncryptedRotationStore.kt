package com.passvault.core.security.rotation

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.security.audit.SecurityEvent

/** Keys and ciphertext are borrowed for the duration of the adapter's exclusive transaction. */
class RotationRecord(val keyContext: String, val aad: ByteArray, val encrypted: EncryptedData)

interface RotationGeneration {
    val activeVek: ByteArray

    /** Includes every encrypted field and attachment chunk at the frozen source revision. */
    suspend fun visitRecords(visitor: suspend (RotationRecord) -> Unit)
    suspend fun stageVerifiedRecord(record: RotationRecord)
    suspend fun wrapRetainedSlotsAndVerify(newVek: ByteArray)
    suspend fun verifyCompleteInventory()
    suspend fun advanceEpochAndAudit(event: SecurityEvent)
}

fun interface GenerationStorage {
    /** Publish all staged bytes, wraps, epoch and audit together on success. Discard staging on failure. */
    suspend fun exclusiveTransaction(block: suspend (RotationGeneration) -> Unit)
}

class EncryptedRotationStore(
    private val crypto: CryptoEngine,
    private val storage: GenerationStorage,
) : RotationStore {
    override suspend fun transaction(block: suspend RotationTransaction.() -> Unit) {
        storage.exclusiveTransaction { generation ->
            object : RotationTransaction {
                override suspend fun reencryptRecordsAndAttachments(newVek: ByteArray) {
                    generation.visitRecords { record ->
                        reencrypt(record, generation.activeVek, newVek, generation)
                    }
                }

                override suspend fun rewrapRetainedSlots(newVek: ByteArray) =
                    generation.wrapRetainedSlotsAndVerify(newVek)

                override suspend fun verifyInventoryAndWraps(newVek: ByteArray) = generation.verifyCompleteInventory()

                override suspend fun incrementGenerationAndAppendRotationEvent() =
                    generation.advanceEpochAndAudit(SecurityEvent.VEK_ROTATED)
            }.block()
        }
    }

    private suspend fun reencrypt(record: RotationRecord, old: ByteArray, fresh: ByteArray, store: RotationGeneration) {
        val oldKey = crypto.deriveSubkey(old, record.keyContext).getOrThrow()
        val plain = try {
            crypto.decrypt(record.encrypted.ciphertext, record.encrypted.nonce, oldKey, record.aad).getOrThrow()
        } finally {
            oldKey.fill(0)
        }
        try {
            val key = crypto.deriveSubkey(fresh, record.keyContext).getOrThrow()
            try {
                val encrypted = crypto.encrypt(plain, key, record.aad).getOrThrow()
                val verified = crypto.decrypt(encrypted.ciphertext, encrypted.nonce, key, record.aad).getOrThrow()
                try {
                    check(crypto.constantTimeEquals(plain, verified))
                } finally {
                    verified.fill(0)
                }
                store.stageVerifiedRecord(RotationRecord(record.keyContext, record.aad, encrypted))
            } finally {
                key.fill(0)
            }
        } finally {
            plain.fill(0)
        }
    }
}
