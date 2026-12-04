package com.passvault.shared.expansion

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.security.VaultUiSecurityCoordinator
import com.passvault.core.security.recovery.EncryptedRecoveryState
import com.passvault.shared.di.ExpansionSession
import okio.Path
import okio.ByteString.Companion.toByteString

internal class ExpansionContext(
    val vaultId: String,
    val directory: Path,
    val crypto: CryptoEngine,
    val coordinator: VaultUiSecurityCoordinator,
    private val session: ExpansionSession,
    private val keys: VaultSessionManager,
) {
    val authentication = ExpansionAuthentication { password ->
        requireCurrent()
        keys.matchesMasterPassword(password).also { requireCurrent() }
    }

    suspend fun requireCurrent() = session.requireCurrent()

    suspend fun leaseKey(): ByteArray = keys.withUnlockedSession {
        requireCurrent()
        it.copyOf()
    }

    suspend fun <T> withKey(use: suspend (ByteArray) -> T): T {
        val key = leaseKey()
        return try {
            use(key).also { requireCurrent() }
        } finally {
            key.fill(0)
        }
    }

    fun state(name: String) = EncryptedRecoveryState(crypto, directory / "$name.pvs", vaultId, name, ::leaseKey)

    companion object {
        suspend fun open(
            vaultId: String, root: Path, crypto: CryptoEngine, coordinator: VaultUiSecurityCoordinator,
            session: ExpansionSession, keys: VaultSessionManager,
        ): ExpansionContext {
            // Rotation intentionally creates a new epoch for state sealed by the old vault key.
            val epoch = keys.withUnlockedSession { key ->
                session.requireCurrent()
                val derived = crypto.deriveSubkey(key, "passvault/expansion-directory/v1").getOrThrow()
                try {
                    derived.toByteString().sha256().hex()
                } finally {
                    derived.fill(0)
                }
            }
            return ExpansionContext(vaultId, root / epoch, crypto, coordinator, session, keys)
        }
    }
}

internal data class ExpansionRecovery(
    val recovery: RecoveryKitController? = null,
    val emergency: EmergencyAccessController? = null,
    val close: (() -> Unit)? = null,
)

internal expect fun createExpansionRecovery(context: ExpansionContext): ExpansionRecovery
internal expect fun platformCertificateExpiry(): CertificateExpiryReader?
