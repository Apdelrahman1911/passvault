package com.passvault.core.database

import androidx.room.useReaderConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.database.attachment.DatabaseOnlyAttachmentLifecycleManager
import com.passvault.core.database.attachment.LocalAttachmentBlobStore
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.database.multivault.VaultStorageSlot
import com.passvault.core.database.repository.CredentialRepositoryImpl
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.SensitiveText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DesktopMultiProcessConcurrencyTest {

    @Test
    fun `desktop database enables wal mode and busy timeout and detects external commits`() = runTest {
        withIsolatedDesktopHome("pv-concurrency-wal-") {
            val slot = VaultStorageSlot.allocate()
            val bootstrapA = createDatabaseBootstrap(slot)
            val bootstrapB = createDatabaseBootstrap(slot)
            val crypto = DesktopCryptoEngine()
            val password = SensitiveText.from("Concurrent-Master-Pass!2026")
            try {
                assertEquals(VaultDatabaseBootstrapResult.Ready, bootstrapA.openAndVerify())
                val dbA = bootstrapA.database()
                val busyTimeout = dbA.useReaderConnection { conn ->
                    conn.usePrepared("PRAGMA busy_timeout") { stmt ->
                        check(stmt.step())
                        stmt.getLong(0)
                    }
                }
                val journalMode = dbA.useReaderConnection { conn ->
                    conn.usePrepared("PRAGMA journal_mode") { stmt ->
                        check(stmt.step())
                        stmt.getText(0).lowercase()
                    }
                }
                assertEquals(10_000L, busyTimeout)
                assertEquals("wal", journalMode)

                val repoA = VaultRepositoryImpl(dbA.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
                repoA.create(password).getOrThrow()
                repoA.unlock(password).getOrThrow()

                assertEquals(VaultDatabaseBootstrapResult.Ready, bootstrapB.openAndVerify())
                val dbB = bootstrapB.database()
                val repoB = VaultRepositoryImpl(dbB.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
                repoB.unlock(password).getOrThrow()

                val itemsA = buildItemRepository(dbA, repoA, crypto)
                val itemsB = buildItemRepository(dbB, repoB, crypto)

                val versionBefore = dbA.queryDataVersion()
                runConcurrentWorkload(itemsA, itemsB)
                val versionAfter = dbA.queryDataVersion()
                assertNotEquals(versionBefore, versionAfter)
                assertEquals(30, itemsA.countActive())
                assertEquals(30, itemsB.countActive())
            } finally {
                password.clear()
                bootstrapB.checkpointAndClose()
                bootstrapA.checkpointAndClose()
            }
        }
    }

    private suspend fun runConcurrentWorkload(
        itemsA: VaultItemRepository,
        itemsB: VaultItemRepository,
    ) = coroutineScope {
        val writesA = async(Dispatchers.IO) {
            repeat(15) { idx -> createNote(itemsA, "GUI Note $idx", "body-a-$idx") }
        }
        val writesB = async(Dispatchers.IO) {
            repeat(15) { idx -> createNote(itemsB, "MCP Note $idx", "body-b-$idx") }
        }
        val readsA = async(Dispatchers.IO) {
            repeat(20) { itemsA.listSummariesPage(limit = 32) }
        }
        val readsB = async(Dispatchers.IO) {
            repeat(20) { itemsB.countActive() }
        }
        awaitAll(writesA, writesB, readsA, readsB)
    }

    @Test
    fun `checkpointAndClose falls back cleanly when another reader holds wal`() = runTest {
        withIsolatedDesktopHome("pv-checkpoint-busy-") {
            val slot = VaultStorageSlot.allocate()
            val bootstrap = createDatabaseBootstrap(slot)
            val crypto = DesktopCryptoEngine()
            val password = SensitiveText.from("Checkpoint-Fallback-Pass!99")
            try {
                assertEquals(VaultDatabaseBootstrapResult.Ready, bootstrap.openAndVerify())
                val db = bootstrap.database()
                val repo = VaultRepositoryImpl(db.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
                repo.create(password).getOrThrow()
                repo.unlock(password).getOrThrow()
                val items = buildItemRepository(db, repo, crypto)
                createNote(items, "Pinned WAL item", "content")

                val dbPath = bootstrap.slotStorage().databasePath
                BundledSQLiteDriver().open(dbPath, SQLITE_OPEN_READONLY).use { externalReader ->
                    externalReader.prepare("BEGIN").use { it.step() }
                    externalReader.prepare("SELECT COUNT(*) FROM credential_records").use { it.step() }
                    try {
                        // Even while another process holds an active WAL read snapshot,
                        // checkpointAndClose must fall back to PASSIVE checkpoint and succeed.
                        assertTrue(bootstrap.checkpointAndClose().isSuccess)
                    } finally {
                        externalReader.prepare("ROLLBACK").use { it.step() }
                    }
                }
            } finally {
                password.clear()
                bootstrap.checkpointAndClose()
            }
        }
    }

    @Test
    fun `emptyTrash permanently removes all trashed items and keeps active items`() = runTest {
        withIsolatedDesktopHome("pv-empty-trash-") {
            val slot = VaultStorageSlot.allocate()
            val bootstrap = createDatabaseBootstrap(slot)
            val crypto = DesktopCryptoEngine()
            val password = SensitiveText.from("Empty-Trash-Pass!2026")
            try {
                assertEquals(VaultDatabaseBootstrapResult.Ready, bootstrap.openAndVerify())
                val db = bootstrap.database()
                val repo = VaultRepositoryImpl(db.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
                repo.create(password).getOrThrow()
                repo.unlock(password).getOrThrow()
                val items = buildItemRepository(db, repo, crypto)

                val kept = createNote(items, "Active Secret", "keep me")
                val trashedOne = createNote(items, "Old Secret 1", "trash 1")
                val trashedTwo = createNote(items, "Old Secret 2", "trash 2")
                items.moveToTrash(trashedOne.id, purgeAt = 9_999_999_999_999L)
                items.moveToTrash(trashedTwo.id, purgeAt = 9_999_999_999_999L)

                assertEquals(1, items.countActive())
                assertEquals(2, items.countTrash())

                val removed = items.emptyTrash()
                assertEquals(2, removed)
                assertEquals(0, items.countTrash())
                assertEquals(1, items.countActive())
                assertEquals(kept.id, items.listSummariesPage(limit = 10).items.single().id)
            } finally {
                password.clear()
                bootstrap.checkpointAndClose()
            }
        }
    }

    @Test
    fun `attachment blob store serializes concurrent writes and sweeps with cross-process lock`() = runTest {
        val tempDir = Files.createTempDirectory("pv-att-lock-")
        try {
            val store = LocalAttachmentBlobStore(tempDir.toString())
            val paths = List(8) { "objects/${UUID.randomUUID()}.pva" }
            coroutineScope {
                val jobs = paths.map { rel ->
                    async(Dispatchers.IO) {
                        store.writeAtomically(rel) { sink ->
                            sink.writeUtf8("encrypted-blob-$rel")
                        }
                    }
                }
                jobs.awaitAll()
            }
            paths.forEach { assertTrue(store.exists(it)) }
            store.removeUnreferencedObjects(setOf(paths.first()))
            assertTrue(store.exists(paths.first()))
            paths.drop(1).forEach { assertTrue(!store.exists(it)) }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun buildItemRepository(
        db: VaultDatabase,
        vault: VaultRepositoryImpl,
        crypto: DesktopCryptoEngine,
    ): VaultItemRepository {
        val credentials = CredentialRepositoryImpl(
            db.credentialDao(),
            db.folderDao(),
            db.tagDao(),
            db.attachmentDao(),
            db.passwordHistoryDao(),
            crypto,
            vault,
            DatabaseOnlyAttachmentLifecycleManager,
        )
        return VaultItemRepository(db, vault, crypto, credentials, DatabaseOnlyAttachmentLifecycleManager)
    }

    private suspend fun createNote(items: VaultItemRepository, title: String, body: String): VaultItem {
        val titleText = SensitiveText.from(title)
        val bodyText = SensitiveText.from(body)
        return try {
            items.create(
                VaultItem(
                    id = CredentialId(""),
                    revision = "",
                    title = titleText,
                    body = ItemPayload.SecureNote(bodyText),
                    createdAt = 0L,
                    updatedAt = 0L,
                ),
            )
        } finally {
            titleText.clear()
            bodyText.clear()
        }
    }

    private suspend fun withIsolatedDesktopHome(prefix: String, block: suspend () -> Unit) {
        val tempHome = Files.createTempDirectory(prefix)
        val previousHome = System.getProperty("user.home")
        System.setProperty("user.home", tempHome.toString())
        try {
            block()
        } finally {
            System.setProperty("user.home", previousHome)
            tempHome.toFile().deleteRecursively()
        }
    }
}
