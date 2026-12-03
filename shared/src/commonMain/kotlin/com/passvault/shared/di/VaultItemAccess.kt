package com.passvault.shared.di

import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.item.VaultItemSummary
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.Credential
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialSummary
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.feature.vault.presentation.VaultTypedSummary
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.days

internal class VaultItemAccess(
    val repository: VaultItemRepository,
    private val database: VaultDatabase,
    val templates: com.passvault.core.database.item.TemplateRepository,
    private val session: com.passvault.core.database.repository.VaultSessionManager,
    private val credentials: CredentialRepository,
) {
    suspend fun exists(id: CredentialId): Boolean {
        if (!isTyped(id)) return false
        return repository.get(id)?.let { it.clearSensitiveValues(); true } ?: false
    }

    suspend fun isTyped(id: CredentialId) = session.withUnlockedSession {
        database.itemEnvelopeDao().state(id.value) != null
    }

    suspend fun typedItems(): List<VaultTypedSummary> = repository.summaries().map {
        it.toTypedSummary()
    }

    suspend fun saveLegacyExpiry(id: CredentialId, expiry: Long?) {
        val current = requireNotNull(credentials.getById(id).getOrThrow())
        try {
            credentials.save(current.copy(expiresAt = expiry?.let(Instant::fromEpochMilliseconds))).getOrThrow()
        } finally {
            current.clearSensitiveValues()
        }
    }

    suspend fun purgeExpiredTrash() {
        repository.purgeExpiredTrash(Clock.System.now().toEpochMilliseconds())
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

}

internal suspend fun VaultItemRepository.summaries(trash: Boolean = false): List<VaultItemSummary> = buildList {
    var cursor = ""
    do {
        val page = if (trash) listTrashSummariesPage(cursor) else listSummariesPage(cursor)
        addAll(page.items)
        cursor = page.nextCursor ?: break
    } while (true)
}

internal fun VaultItemSummary.toTypedSummary() = VaultTypedSummary(
    summary = CredentialSummary.Decrypted(
        id, type.credentialType(), title, null, favorite, folder, tags, PasswordHealth.UNKNOWN,
        lastUsedAt?.let(Instant::fromEpochMilliseconds),
        Instant.fromEpochMilliseconds(createdAt), Instant.fromEpochMilliseconds(updatedAt),
        expiresAt?.let(Instant::fromEpochMilliseconds),
    ),
    typedItemKind = type.name,
    expiresAtEpochMs = expiresAt,
)

private fun VaultItemType.credentialType() = when (this) {
    VaultItemType.LOGIN -> CredentialType.Login
    VaultItemType.SECURE_NOTE -> CredentialType.SecureNote
    VaultItemType.CREDIT_CARD, VaultItemType.DEBIT_CARD -> CredentialType.PaymentCard
    VaultItemType.IDENTITY -> CredentialType.Identity
    VaultItemType.API_KEY -> CredentialType.ApiKey
    VaultItemType.LICENSE_KEY -> CredentialType.LicenseKey
    VaultItemType.RECOVERY_CODES -> CredentialType.RecoveryCodes
    VaultItemType.WIFI_CREDENTIAL -> CredentialType.WiFiCredential
    else -> CredentialType.Custom(name)
}

/** The legacy form does not own the expiry field, which is edited from detail. */
internal class ExpiryPreservingCredentialRepository(
    private val delegate: CredentialRepository,
) : CredentialRepository by delegate {
    override suspend fun save(credential: Credential): Result<CredentialId> =
        delegate.getById(credential.id).fold(
            onSuccess = { existing ->
                val expiry = existing?.expiresAt
                existing?.clearSensitiveValues()
                delegate.save(credential.copy(expiresAt = credential.expiresAt ?: expiry))
            },
            onFailure = { Result.failure(it) },
        )
}
