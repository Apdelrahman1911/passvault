package com.passvault.shared.di

import com.passvault.core.database.item.VaultItemSummary
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.Credential
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.core.testing.fakes.FakeCredentialRepository
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class VaultItemAccessTest {
    @Test
    fun typedProjectionKeepsExactCardKindAndExpiry() {
        val row = VaultItemSummary(
            CredentialId("card"), "revision", VaultItemType.DEBIT_CARD, "Savings card",
            null, emptySet(), true, 4, 8, null, 19, null, null,
        )
        val item = row.toTypedSummary()
        assertEquals("DEBIT_CARD", item.typedItemKind)
        assertEquals(CredentialType.PaymentCard, item.summary.type)
        assertEquals(19L, item.expiresAtEpochMs)
    }

    @Test
    fun regularLegacyFormSaveRetainsExpiry() = runTest {
        val expiry = Instant.fromEpochMilliseconds(1000)
        val time = Instant.fromEpochMilliseconds(1)
        val original = Credential(
            CredentialId("login"), CredentialType.Login, "Before", null, null, SensitiveText.from("secret"),
            emptyList(), null, emptyList(), emptyList(), emptyList(), emptyList(), null, emptySet(),
            false, emptyList(), emptyList(), time, time, null, expiresAt = expiry,
        )
        var submitted: Credential? = null
        val delegate = object : CredentialRepository by FakeCredentialRepository() {
            override suspend fun getById(id: CredentialId) = Result.success(original.copy(
                password = SensitiveText.from("secret"),
            ))

            override suspend fun save(credential: Credential): Result<CredentialId> {
                submitted = credential
                return Result.success(credential.id)
            }
        }
        try {
            val edited = original.copy(title = "After", expiresAt = null)
            ExpiryPreservingCredentialRepository(delegate).save(edited).getOrThrow()
            assertEquals(expiry, submitted?.expiresAt)
            assertEquals("After", submitted?.title)
            assertEquals("secret", submitted?.password?.toStringUnsafe())
        } finally {
            original.clearSensitiveValues()
        }
    }
}
