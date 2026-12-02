package com.passvault.core.database.repository

import com.passvault.core.database.attachment.DatabaseOnlyAttachmentLifecycleManager
import com.passvault.core.database.item.ItemStateCodec
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.domain.item.CardDetails
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.RecoveryCode
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.SensitiveText
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultItemRepositoryTest : RepositorySecurityIntegrationFixture() {
    private fun items() = VaultItemRepository(
        database, vaultRepository, cryptoEngine, credentialRepository, DatabaseOnlyAttachmentLifecycleManager,
        maxRevisions = 2,
    )

    @Test
    fun `all eighteen bodies survive Room and sodium round trip`() = runTest {
        createAndUnlockVault()
        val items = items()
        val secret = SensitiveText.from("sensitive fixture")
        try {
            val card = CardDetails(secret, secret, 3, 2030, secret, null, null)
            val bodies = listOf(
                ItemPayload.Login(password = secret, urls = emptyList()), ItemPayload.CreditCard(card),
                ItemPayload.DebitCard(card), ItemPayload.SecureNote(secret), ItemPayload.Identity(fullName = secret),
                ItemPayload.Passport(number = secret),
                ItemPayload.DriversLicense(number = secret, classes = listOf(secret)),
                ItemPayload.SshKey(privateKey = secret), ItemPayload.ApiKey(key = secret, scopes = listOf(secret)),
                ItemPayload.WiFiCredential(password = secret), ItemPayload.DatabaseCredential(password = secret),
                ItemPayload.ServerCredential(password = secret), ItemPayload.LicenseKey(license = secret),
                ItemPayload.RecoveryCodes(codes = listOf(RecoveryCode(secret, null))),
                ItemPayload.BankAccount(iban = secret),
                ItemPayload.EncryptedFile(emptyList()), ItemPayload.Certificate(privatePem = secret),
                ItemPayload.CustomTemplate("sensitive fixture", "rev"),
            )
            bodies.forEach { body ->
                val saved = items.create(
                    VaultItem(CredentialId(""), "", secret, body, createdAt = 0, updatedAt = 0, expiresAt = 100),
                )
                val restored = assertNotNull(items.get(saved.id))
                val encrypted = assertNotNull(database.itemEnvelopeDao().state(saved.id.value))
                assertFalse(encrypted.payload.decodeToString().contains("sensitive fixture"))
                assertContentEquals(ItemStateCodec.encode(saved), ItemStateCodec.encode(restored))
                restored.clearSensitiveValues()
            }
            assertEquals(18, items.findExpiringBefore(101).size)
            assertTrue(items.findExpiringBefore(100).isEmpty())
            assertTrue(credentialRepository.getAllSummaries().getOrThrow().isEmpty())
        } finally {
            secret.clear()
        }
    }

    @Test
    fun `bounded history survives restore and duplication starts a new identity`() = runTest {
        createAndUnlockVault()
        val items = items()
        val secret = SensitiveText.from("test title")
        try {
            val saved = items.create(
                VaultItem(CredentialId(""), "", secret, ItemPayload.SecureNote(secret), createdAt = 0, updatedAt = 0),
            )
            val edited = items.update(saved.copy(expiresAt = 42))
            val copy = items.duplicateItem(saved.id)
            assertTrue(copy.id != saved.id)
            assertTrue(items.revisions(copy.id).isEmpty())
            val restored = items.restoreRevision(saved.id, saved.revision)
            assertNull(restored.expiresAt)
            assertEquals(listOf(edited.revision, saved.revision), items.revisions(saved.id))
            items.moveToTrash(saved.id, Long.MAX_VALUE)
            assertNull(items.get(saved.id))
            assertEquals(2, items.revisions(saved.id).size)
            items.restoreFromTrash(saved.id)
            items.clearHistory(saved.id)
            assertTrue(items.revisions(saved.id).isEmpty())
            items.moveToTrash(saved.id, Long.MAX_VALUE)
            items.purgeExpiredTrash(Long.MAX_VALUE)
            assertNull(database.itemEnvelopeDao().state(saved.id.value))
            assertTrue(items.revisions(saved.id).isEmpty())
            assertNotNull(items.get(copy.id))
        } finally {
            secret.clear()
        }
    }
}
