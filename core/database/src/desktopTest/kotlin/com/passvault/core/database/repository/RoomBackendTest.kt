package com.passvault.core.database.repository

import com.passvault.core.database.attachment.DatabaseOnlyAttachmentLifecycleManager
import com.passvault.core.database.entity.PasskeyRecordEntity
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.Folder
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.Tag
import com.passvault.core.domain.model.TagId
import com.passvault.core.domain.model.TotpConfiguration
import com.passvault.core.domain.model.UrlValue
import com.passvault.core.security.productivity.BulkOperation
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class RoomBackendTest : RepositorySecurityIntegrationFixture() {
    private fun items() = VaultItemRepository(
        database, vaultRepository, cryptoEngine, credentialRepository, DatabaseOnlyAttachmentLifecycleManager,
    )

    private fun item(id: String) = VaultItem(
        CredentialId(id), "", SensitiveText.from("private title"),
        ItemPayload.Login(urls = listOf(SensitiveText.from("http://example.com"))),
        createdAt = 0, updatedAt = 0, expiresAt = 42,
    )

    @Test
    fun healthClassifierReceivesOnlyLowercaseHostsForLegacyAndTypedLogins() = runTest {
        createAndUnlockVault()
        val observed = mutableMapOf<CredentialId, Set<String>>()
        val health = CredentialRepositoryImpl(
            { id, hosts ->
                observed[id] = hosts
                "www.bank.test" in hosts
            },
            database.credentialDao(), database.folderDao(), database.tagDao(), database.attachmentDao(),
            database.passwordHistoryDao(), cryptoEngine, vaultRepository,
        )
        val legacy = sampleCredential().copy(urls = listOf(
            UrlValue("https://WWW.Bank.Test:443/private?token=secret#fragment"),
            UrlValue("http://www.bank.test/other"),
        ))
        try {
            health.save(legacy).getOrThrow()
        } finally {
            legacy.clearSensitiveValuesForTest()
        }
        val typed = VaultItem(
            CredentialId(""), "", SensitiveText.from("login"), ItemPayload.Login(urls = listOf(
                SensitiveText.from("https://user:password@ID.Bank.Test:8443/path?token=secret"),
                SensitiveText.from("https://Mail.TEST/#account@other.test"),
                SensitiveText.from("invalid url"),
            )), createdAt = 0, updatedAt = 0,
        )
        val typedId = try { items().create(typed).id } finally { typed.clearSensitiveValues() }
        val inputs = health.getCredentialsForHealthAnalysis().getOrThrow()
        try {
            assertEquals(
                mapOf(legacy.id to setOf("www.bank.test"), typedId to setOf("id.bank.test", "mail.test")),
                observed,
            )
            assertEquals(
                mapOf(legacy.id to true, typedId to false),
                inputs.associate { it.id to it.sensitiveAccountWithoutTwoFactor },
            )
        } finally {
            inputs.forEach {
                it.username?.clear()
                it.email?.clear()
                it.password?.clear()
            }
        }
    }

    @Test
    fun revisionCheckedBulkEditsCommitTogetherAndRejectStaleSecondRow() = runTest {
        createAndUnlockVault()
        val repo = items()
        val legacy = sampleCredential()
        try { credentialRepository.save(legacy).getOrThrow() } finally { legacy.clearSensitiveValuesForTest() }
        val typed = item("temporary")
        val typedId = try { repo.create(typed).id } finally { typed.clearSensitiveValues() }
        val folder = Folder(FolderId("move"), null, "Moved", null, 0, Instant.fromEpochMilliseconds(0))
        val tag = Tag(TagId("tag"), "Tagged", null)
        folderRepository.save(folder).getOrThrow()
        tagRepository.save(tag).getOrThrow()
        val operations = listOf(
            BulkOperation.Move(folder.id.value), BulkOperation.AddTag(tag.id.value),
            BulkOperation.RemoveTag(tag.id.value), BulkOperation.Trash, BulkOperation.Restore,
        )
        suspend fun revisions(): Map<String, String> {
            val items = repo.list() + repo.trash()
            return try {
                items.associate { it.id.value to it.revision }
            } finally {
                items.forEach { it.clearSensitiveValues() }
            }
        }
        for (operation in operations) {
            val before = revisions()
            val histories = before.keys.associateWith { repo.revisions(CredentialId(it)) }
            val stale = linkedMapOf(legacy.id.value to before.getValue(legacy.id.value), typedId.value to "stale")
            assertFailsWith<IllegalStateException> { repo.applyBulk(stale, operation) }
            assertEquals(before, revisions())
            assertEquals(histories, before.keys.associateWith { repo.revisions(CredentialId(it)) })

            repo.applyBulk(before, operation)
            val rows = if (operation == BulkOperation.Trash) repo.trash() else repo.list()
            try {
                assertEquals(setOf(legacy.id, typedId), rows.map { it.id }.toSet())
                for (row in rows) {
                    assertTrue(row.revision != before.getValue(row.id.value))
                    when (operation) {
                        is BulkOperation.Move -> assertEquals(folder.id, row.folder)
                        is BulkOperation.AddTag -> assertEquals(setOf(tag.id), row.tags)
                        is BulkOperation.RemoveTag -> assertTrue(row.tags.isEmpty())
                        BulkOperation.Trash ->
                            assertTrue(requireNotNull(row.trashPurgeAt) > requireNotNull(row.deletedAt))
                        BulkOperation.Restore -> {
                            assertNull(row.deletedAt)
                            assertNull(row.trashPurgeAt)
                        }
                    }
                }
            } finally {
                rows.forEach { it.clearSensitiveValues() }
            }
        }
    }

    @Test
    fun importRejectsStaleRevisionsAndSessionsAndRollsBackFolderAndItemWrites() = runTest {
        createAndUnlockVault()
        val backend = RoomImportBatchBackend(database, vaultRepository, items(), folderRepository, tagRepository)
        val revision = backend.read().revision
        val root = Folder(FolderId("root"), null, "Root", null, 0, Instant.fromEpochMilliseconds(0))
        val child = root.copy(id = FolderId("child"), name = "Child", parentId = root.id)
        val imported = item("new").copy(folder = child.id)
        assertFails { backend.publish(revision, listOf(root, child), listOf(imported, imported), emptyList()) }
        assertTrue(folderRepository.getAll().getOrThrow().isEmpty())
        assertTrue(backend.read().items.isEmpty())
        backend.publish(revision, listOf(root, child), listOf(imported), emptyList())
        assertFails { backend.publish(revision, emptyList(), emptyList(), emptyList()) }
        assertTrue(folderRepository.save(root.copy(parentId = child.id)).isFailure)
        assertEquals(root.id, folderRepository.getById(child.id).getOrThrow()?.parentId)
        val tag = Tag(TagId("tag"), "tag name", null)
        tagRepository.save(tag).getOrThrow()
        items().bulkTag(setOf(imported.id), setOf(tag.id))
        backend.publish(backend.read().revision, emptyList(), emptyList(), listOf(imported.copy(expiresAt = 84)))
        val current = backend.read()
        assertEquals(setOf(tag.id), current.items.single().tags)
        assertEquals(84L, current.items.single().expiresAt)
        vaultRepository.lock().getOrThrow()
        assertFails { backend.read() }
        val password = SensitiveText.from("correct horse battery staple")
        try { vaultRepository.unlock(password).getOrThrow() } finally { password.clear() }
        assertFails { backend.publish(current.revision, emptyList(), emptyList(), emptyList()) }
    }

    @Test
    fun encryptedPasskeyReplacementRollsBackAndLeaseExpires() = runTest {
        createAndUnlockVault()
        val backend = RoomPasskeyVaultBackend(database, vaultRepository)
        val row = PasskeyRecordEntity(ByteArray(32), ByteArray(24), byteArrayOf(4))
        val expired = backend.transaction { _, rows ->
            rows.insert(row)
            rows
        }
        assertFails { expired.all() }
        assertFails {
            backend.transaction { _, rows ->
                rows.replace(PasskeyRecordEntity(row.id, row.nonce, byteArrayOf(5)))
                rows.insert(row)
            }
        }
        backend.transaction { _, rows ->
            assertContentEquals(row.ciphertext, rows.find(row.id)?.ciphertext)
            rows.replace(PasskeyRecordEntity(row.id, row.nonce, byteArrayOf(6)))
        }
        backend.transaction { _, rows -> assertContentEquals(byteArrayOf(6), rows.all().single().ciphertext) }
        val reservations = List(8) {
            async {
                backend.transaction { _, rows ->
                    val previous = requireNotNull(rows.find(row.id)).ciphertext.single().toInt()
                    yield()
                    val next = previous + 1
                    rows.replace(PasskeyRecordEntity(row.id, row.nonce, byteArrayOf(next.toByte())))
                    next
                }
            }
        }.awaitAll()
        assertEquals((7..14).toList(), reservations.sorted())
        vaultRepository.lock().getOrThrow()
        assertFails { backend.transaction { _, rows -> rows.all() } }
    }

    @Test
    fun typedAndLegacyHealthAndBulkTrashReflectLiveData() = runTest {
        createAndUnlockVault()
        val repo = items()
        val saved = repo.create(item("temporary"))
        val expiry = Instant.fromEpochMilliseconds(84)
        val legacy = sampleCredential().copy(
            folderId = null, tagIds = emptySet(), expiresAt = expiry,
            urls = listOf(UrlValue("http://example.com")),
            totp = TotpConfiguration(SensitiveText.from("JBSWY3DPEHPK3PXP")),
        )
        credentialRepository.save(legacy).getOrThrow()
        val health = credentialRepository.getCredentialsForHealthAnalysis().getOrThrow().associateBy { it.id }
        assertEquals(true, health.getValue(legacy.id).hasStoredTotp)
        assertEquals(expiry, health.getValue(legacy.id).expiresAt)
        assertEquals(false, health.getValue(saved.id).hasStoredTotp)
        assertEquals(42L, health.getValue(saved.id).expiresAt?.toEpochMilliseconds())
        assertTrue(health.values.all { it.insecureHttp == true })
        assertFalse(health.values.toString().contains("private title"))
        assertFails { repo.bulkTrash(linkedSetOf(saved.id, CredentialId("missing")), Long.MAX_VALUE) }
        assertTrue(repo.trash().isEmpty())
        repo.bulkTrash(setOf(saved.id, legacy.id), Long.MAX_VALUE)
        assertTrue(credentialRepository.getCredentialsForHealthAnalysis().getOrThrow().isEmpty())
        repo.restoreFromTrash(saved.id)
        val folder = Folder(FolderId("move"), null, "Moved", null, 0, expiry)
        folderRepository.save(folder).getOrThrow()
        repo.bulkMove(setOf(saved.id), folder.id)
        assertEquals(folder.id, repo.get(saved.id)?.folder)
        folderRepository.delete(folder.id).getOrThrow()
        assertNull(repo.get(saved.id)?.folder)
    }

    @Test
    fun addingTotpToFavoritedEditedCredentialPersistsCleanly() = runTest {
        createAndUnlockVault()
        val initial = sampleCredential().copy(folderId = null, tagIds = emptySet(), totp = null)
        val id = credentialRepository.save(initial).getOrThrow()
        val loadedAfterCreate = requireNotNull(credentialRepository.getById(id).getOrThrow())
        credentialRepository.save(loadedAfterCreate.copy(title = "${loadedAfterCreate.title} edited")).getOrThrow()
        credentialRepository.updateFavorite(id, true).getOrThrow()
        val loadedBeforeTotp = requireNotNull(credentialRepository.getById(id).getOrThrow())
        val updatedWithTotp = loadedBeforeTotp.copy(
            totp = TotpConfiguration(SensitiveText.from("JBSWY3DPEHPK3PXP")),
        )
        credentialRepository.save(updatedWithTotp).getOrThrow()
        val reloaded = requireNotNull(credentialRepository.getById(id).getOrThrow())
        assertEquals("JBSWY3DPEHPK3PXP", reloaded.totp?.secret?.toStringUnsafe())
        assertEquals(true, reloaded.isFavorite)
    }
}
