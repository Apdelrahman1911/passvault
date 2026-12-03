package com.passvault.shared.di

import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.item.UnsupportedItemFormatException
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialSummary
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.model.PasswordHealth
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.days

internal class VaultItemAccess(
    val repository: VaultItemRepository,
    private val database: VaultDatabase,
    val templates: com.passvault.core.database.item.TemplateRepository,
    private val session: com.passvault.core.database.repository.VaultSessionManager,
) {
    suspend fun exists(id: CredentialId): Boolean {
        if (!isTyped(id)) return false
        return repository.get(id)?.let { it.clearSensitiveValues(); true } ?: false
    }

    suspend fun isTyped(id: CredentialId) = session.withUnlockedSession {
        database.itemEnvelopeDao().state(id.value) != null
    }

    suspend fun summaries(): List<CredentialSummary.Decrypted> = buildList {
        var after = ""
        while (true) {
            val rows = session.withUnlockedSession { database.itemEnvelopeDao().states(after, 32) }
            if (rows.isEmpty()) break
            for (row in rows) {
                val item = try {
                    repository.get(CredentialId(row.credentialId))
                } catch (_: UnsupportedItemFormatException) {
                    null
                } ?: continue
                try { add(item.summary()) } finally { item.clearSensitiveValues() }
            }
            after = rows.last().credentialId
        }
    }

    suspend fun updateFavorite(id: CredentialId, favorite: Boolean): Boolean {
        if (!isTyped(id)) return false
        val item = requireNotNull(repository.get(id))
        try { repository.update(item.copy(favorite = favorite)).clearSensitiveValues() }
        finally { item.clearSensitiveValues() }
        return true
    }

    suspend fun trash(id: CredentialId) {
        repository.moveToTrash(id, (Clock.System.now() + 30.days).toEpochMilliseconds()).clearSensitiveValues()
    }

    private fun VaultItem.summary() = CredentialSummary.Decrypted(
        id, when (body.type) {
            VaultItemType.LOGIN -> CredentialType.Login
            VaultItemType.SECURE_NOTE -> CredentialType.SecureNote
            VaultItemType.CREDIT_CARD, VaultItemType.DEBIT_CARD -> CredentialType.PaymentCard
            VaultItemType.IDENTITY -> CredentialType.Identity
            VaultItemType.API_KEY -> CredentialType.ApiKey
            VaultItemType.LICENSE_KEY -> CredentialType.LicenseKey
            VaultItemType.RECOVERY_CODES -> CredentialType.RecoveryCodes
            VaultItemType.WIFI_CREDENTIAL -> CredentialType.WiFiCredential
            else -> CredentialType.Custom(body.type.name)
        }, title.toStringUnsafe(), null, favorite, folder, tags, PasswordHealth.UNKNOWN,
        lastUsedAt?.let(Instant::fromEpochMilliseconds),
        Instant.fromEpochMilliseconds(createdAt), Instant.fromEpochMilliseconds(updatedAt),
    )
}
