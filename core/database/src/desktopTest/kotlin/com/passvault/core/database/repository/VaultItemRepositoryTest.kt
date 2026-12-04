package com.passvault.core.database.repository

import androidx.room.useWriterConnection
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
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultItemRepositoryTest : RepositorySecurityIntegrationFixture() {
    private fun items(clock: Clock = Clock.System) = VaultItemRepository(
        database, vaultRepository, cryptoEngine, credentialRepository, DatabaseOnlyAttachmentLifecycleManager,
        maxRevisions = 2,
        clock = clock,
    )

    @Test
    fun `sync snapshot rejects concurrent edits and can restore content under another id`() = runTest {
        createAndUnlockVault()
        val repository = items()
        val title = SensitiveText.from("Original fixture")
        val renamed = SensitiveText.from("Edited fixture")
        try {
            val original = repository.create(
                VaultItem(CredentialId(""), "", title, ItemPayload.SecureNote(title), createdAt = 0, updatedAt = 0),
            )
            val stale = repository.syncSnapshot {}
            val edited = repository.update(original.copy(title = renamed))
            assertFalse(repository.applySyncSnapshot(stale, emptyMap()) {})
            val current = repository.syncSnapshot {}
            assertEquals(setOf(edited.id.value), current.keys)
            val target = "671dbc04-6aa3-462c-a95b-1b4a6aa99523"
            assertTrue(repository.applySyncSnapshot(current, mapOf(target to current.getValue(edited.id.value))) {})
            assertEquals(mapOf(target to current.getValue(edited.id.value)), repository.syncSnapshot {})
            assertEquals(original.id, repository.listTrashSummariesPage().items.single().id)
        } finally {
            title.clear()
            renamed.clear()
        }
    }

    @Test
    fun `trash deadline is inclusive and summaries retain item types and expiry`() = runTest {
        createAndUnlockVault()
        var millis = 100L
        val items = items(object : Clock { override fun now() = Instant.fromEpochMilliseconds(millis) })
        val title = SensitiveText.from("Clock fixture")
        try {
            val saved = items.create(
                VaultItem(CredentialId(""), "", title, ItemPayload.SecureNote(title),
                    createdAt = 0, updatedAt = 0, expiresAt = 300),
            )
            assertEquals(300L, items.listSummariesPage().items.single().expiresAt)
            millis = 150L
            items.moveToTrash(saved.id, 200L).clearSensitiveValues()
            assertEquals(1, items.countTrash())
            assertEquals(0, items.countActive())
            items.purgeExpiredTrash(199L)
            assertEquals(saved.id, items.listTrashSummariesPage().items.single().id)
            items.purgeExpiredTrash(200L)
            assertEquals(0, items.countTrash())
        } finally {
            title.clear()
        }
    }

    @Test
    fun `typed trash summary rejects a modified routing timestamp`() = runTest {
        createAndUnlockVault()
        val repository = items()
        val title = SensitiveText.from("Trash routing fixture")
        try {
            val item = repository.create(
                VaultItem(CredentialId(""), "", title, ItemPayload.SecureNote(title), createdAt = 0, updatedAt = 0),
            )
            repository.moveToTrash(item.id, Long.MAX_VALUE).clearSensitiveValues()
            database.useWriterConnection { writer ->
                writer.usePrepared("UPDATE typed_item_summary_index SET deleted_at = 1 WHERE credential_id = ?") {
                    it.bindText(1, item.id.value)
                    it.step()
                }
            }
            assertFailsWith<CredentialRoutingIntegrityException> { repository.listTrashSummariesPage() }
        } finally {
            title.clear()
        }
    }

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
