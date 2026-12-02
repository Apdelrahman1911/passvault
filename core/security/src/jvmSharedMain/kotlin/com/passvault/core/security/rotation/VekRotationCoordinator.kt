package com.passvault.core.security.rotation

import com.passvault.core.crypto.CryptoEngine

/** Adapter owns the exclusive generation transaction and discards staging on any exception or cancellation. */
interface RotationStore {
    suspend fun transaction(block: suspend RotationTransaction.() -> Unit)
}

interface RotationTransaction {
    suspend fun reencryptRecordsAndAttachments(newVek: ByteArray)
    suspend fun rewrapRetainedSlots(newVek: ByteArray)
    suspend fun verifyInventoryAndWraps(newVek: ByteArray)
    suspend fun incrementGenerationAndAppendRotationEvent()
}

class VekRotationCoordinator(
    private val crypto: CryptoEngine,
    private val gate: ReauthenticationGate,
    private val store: RotationStore,
) {
    suspend fun rotate(vaultId: String) {
        gate.consume(SensitiveAction.ROTATE, vaultId)
        val fresh = crypto.generateMasterKey().getOrThrow()
        try {
            require(fresh.size == 32)
            store.transaction {
                reencryptRecordsAndAttachments(fresh)
                rewrapRetainedSlots(fresh)
                verifyInventoryAndWraps(fresh)
                incrementGenerationAndAppendRotationEvent()
            }
        } finally {
            fresh.fill(0)
        }
    }
}
