package com.passvault.core.database.backup

/**
 * Vault-scoped port for a future credential source. The provider must apply the vault's explicit export policy
 * and the credential's backup eligibility before counting or emitting a software record. Device-bound handles,
 * public aliases, and hardware key material have no representation in the export API.
 *
 * Enumeration shares the backup's Room read transaction. Replacement and insertion participate in its Room write
 * transaction, or use a new unpublished slot. A provider must verify its per-credential AEAD and embedded identity,
 * RP binding, algorithm, and software private-key representation before enabling restored registrations.
 */
interface PortablePasskeyBackupAdapter {
    suspend fun counts(): PasskeyBackupCounts
    suspend fun forEachEligibleSoftwareRecord(consume: suspend (PortableSoftwarePasskey) -> Unit)
    suspend fun clearPortableRecords()
    suspend fun insertPortableRecord(record: PortableSoftwarePasskey)
    suspend fun verifyRestoredRecords()
}

data class PasskeyBackupCounts(
    val eligibleSoftware: Int = 0,
    val skippedDeviceBound: Int = 0,
    val skippedByPolicy: Int = 0,
) {
    init {
        require(listOf(eligibleSoftware, skippedDeviceBound, skippedByPolicy).all { it in 0..MAX_COUNT })
    }

    private companion object {
        const val MAX_COUNT = 65_536
    }
}

/** An opaque 32-byte WebAuthn credential ID and the provider's vault-key-encrypted software credential source. */
class PortableSoftwarePasskey(
    val credentialId: ByteArray,
    val nonce: ByteArray,
    val encryptedSoftwareCredential: ByteArray,
) {
    override fun toString(): String = "PortableSoftwarePasskey([REDACTED])"
}
