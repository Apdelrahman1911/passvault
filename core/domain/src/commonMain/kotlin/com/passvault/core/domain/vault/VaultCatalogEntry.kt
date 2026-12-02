package com.passvault.core.domain.vault

import kotlinx.serialization.Serializable

@Serializable
enum class VaultSecurityMode { SHARED_PASSWORD, INDEPENDENT_PASSWORD }

/** The catalog ID is a local storage handle. vaultIdentity is authenticated at unlock. */
@Serializable
data class VaultCatalogEntry(
    val id: String,
    val name: String,
    val iconKey: String,
    val colorToken: String,
    val createdAt: Long,
    val lastUnlockedAt: Long?,
    val databaseFileName: String,
    val attachmentRootName: String,
    val isDefault: Boolean,
    val securityMode: VaultSecurityMode,
    val autoLockTimeoutMinutes: Int,
    val biometricEnabled: Boolean,
    val vaultIdentity: String?,
    val identityBinding: String? = null,
) {
    override fun toString(): String = "VaultCatalogEntry([REDACTED])"
}
