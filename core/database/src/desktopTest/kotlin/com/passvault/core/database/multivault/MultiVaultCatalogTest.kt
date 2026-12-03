package com.passvault.core.database.multivault

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.database.LocalVaultDatabaseStorage
import com.passvault.core.database.VaultDatabaseBootstrap
import com.passvault.core.database.backup.VaultBackupService
import com.passvault.core.database.backup.BackupContentSource
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.MasterPasswordPolicy
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.vault.VaultSecurityMode
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toOkioPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MultiVaultCatalogTest {
    @Test
    fun `adopt in place and isolate independently unlocked slots with the same password`() = runTest {
        val root = Files.createTempDirectory("passvault-catalog")
        val crypto = DesktopCryptoEngine()
        val password = SensitiveText.from("correct horse battery staple")
        val catalogKey = crypto.generateMasterKey().getOrThrow()
        val storage = TestSlots(root, crypto)
        val sessions = MultiVaultSessionManager(crypto, storage::open)
        val path = root.resolve("catalog")
        val catalog = VaultCatalogRepository(path.toOkioPath(), crypto, catalogKey::copyOf, storage, sessions)
        try {
            storage.provision(VaultStorageSlot.Legacy, password)
            val before = Files.readAllBytes(root.resolve("passvault.db"))
            val legacy = catalog.list().single()
            assertTrue(legacy.isDefault)
            assertTrue(before.contentEquals(Files.readAllBytes(root.resolve("passvault.db"))))
            val second = catalog.create("private display name", password, VaultSecurityMode.INDEPENDENT_PASSWORD)
            assertFalse(Files.readAllBytes(path).decodeToString().contains(second.name))
            val firstId = catalog.unlock(legacy.id, password)
            val secondId = catalog.unlock(second.id, password)
            val encrypted = sessions.withVault(firstId) { _, key ->
                crypto.encrypt(byteArrayOf(1, 2, 3), key).getOrThrow()
            }
            sessions.withVault(secondId) { _, key ->
                assertTrue(crypto.decrypt(encrypted.ciphertext, encrypted.nonce, key).isFailure)
            }
            val item = sessions.items(firstId).create(
                VaultItem(
                    CredentialId(""), "", password, ItemPayload.SecureNote(password), createdAt = 0, updatedAt = 0,
                ),
            )
            val copy = sessions.duplicateItem(item.id, firstId, secondId)
            assertEquals(mapOf(secondId to listOf(copy.id)), sessions.search(setOf(secondId), "horse"))
            sessions.lock(firstId)
            assertEquals(setOf(secondId), sessions.unlockedVaults())
            catalog.switch(second.id)
            assertTrue(sessions.unlockedVaults().isEmpty())
            assertEquals(second.id, catalog.selected()?.id)
            val incorrect = SensitiveText.from("incorrect vault password")
            try {
                kotlin.test.assertFails { catalog.deleteWithWipe(second.id, incorrect) }
                assertEquals(second.id, catalog.selected()?.id)
            } finally {
                incorrect.clear()
            }
            catalog.deleteWithWipe(second.id, password)
            assertEquals(listOf(legacy.id), catalog.list().map { it.id })
        } finally {
            sessions.lockAll()
            password.clear()
            catalogKey.fill(0)
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `staged legacy restore retains the old slot until explicit recovery`() = runTest {
        val root = Files.createTempDirectory("passvault-restore-slots")
        val password = SensitiveText.from("correct horse battery staple")
        val backupPassword = SensitiveText.from("a different well protected backup password")
        val crypto = DesktopCryptoEngine()
        val catalogKey = crypto.generateMasterKey().getOrThrow()
        val local = LocalVaultSlotStorage({ slot -> bootstrap(root, slot) }, crypto)
        val sessions = MultiVaultSessionManager(crypto, local::open)
        try {
            val fixture = TestSlots(root, crypto)
            fixture.provision(VaultStorageSlot.Legacy, password)
            val database = fixture.open(VaultStorageSlot.Legacy)
            val repo = VaultRepositoryImpl(database.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
            val bytes = try {
                repo.unlock(password).getOrThrow()
                VaultBackupService(database.vaultBackupDao(), crypto, repo, repo)
                    .createBackup(backupPassword).getOrThrow()
            } finally {
                repo.lock()
                database.close()
            }
            val catalog = VaultCatalogRepository(
                root.resolve("catalog").toOkioPath(), crypto, catalogKey::copyOf, local, sessions,
            )
            val legacy = catalog.list().single()
            catalog.unlock(legacy.id, password)
            val replacement = catalog.restoreBackup(Input(bytes), backupPassword, password, "Restored", legacy.id)
            assertEquals(replacement.id, catalog.selected()?.id)
            assertEquals(listOf(legacy.id), catalog.recoverySlots().map { it.id })
            assertEquals(1, catalog.list().size)
            catalog.activateRecovery(legacy.id, replacement.id, password)
            assertEquals(legacy.id, catalog.selected()?.id)
            assertEquals(1, catalog.list().size)
        } finally {
            sessions.lockAll()
            password.clear()
            backupPassword.clear()
            catalogKey.fill(0)
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `temporary restore password always satisfies master password policy`() = runTest {
        val root = Files.createTempDirectory("passvault-temp-restore-pw")
        val crypto = DesktopCryptoEngine()
        val local = LocalVaultSlotStorage({ slot -> bootstrap(root, slot) }, crypto)
        try {
            repeat(200) {
                val temporary = local.temporaryRestorePassword()
                try {
                    assertTrue(MasterPasswordPolicy.accepts(temporary))
                } finally {
                    temporary.clear()
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun bootstrap(root: Path, slot: VaultStorageSlot): VaultDatabaseBootstrap {
        val parent = slot.directoryName?.let { Files.createDirectories(root.resolve(it)) } ?: root
        val path = parent.resolve("passvault.db")
        return VaultDatabaseBootstrap(
            storage = LocalVaultDatabaseStorage(
                path.toString(), parent.resolve("attachments").toString(), parent.resolve("recovery").toString(),
                parent.resolve("recovery").toString(), parent.resolve("diagnostic").toString(),
            ),
            databaseFactory = {
                Room.databaseBuilder<VaultDatabase>(name = path.toString()).setDriver(BundledSQLiteDriver()).build()
            },
        )
    }

    private class Input(private val bytes: ByteArray) : BackupContentSource {
        private var offset = 0
        override val declaredSizeBytes = bytes.size.toLong()
        override suspend fun read(buffer: ByteArray): Int {
            val size = minOf(buffer.size, bytes.size - offset)
            if (size == 0) return -1
            bytes.copyInto(buffer, 0, offset, offset + size)
            offset += size
            return size
        }
        override suspend fun rewind() { offset = 0 }
        override suspend fun close() = Unit
    }

    private class TestSlots(private val root: Path, private val crypto: DesktopCryptoEngine) : VaultSlotStorage {
        override val legacyDatabaseName = "passvault.db"
        override suspend fun legacyExists() = Files.exists(root.resolve(legacyDatabaseName))

        fun open(slot: VaultStorageSlot): VaultDatabase =
            Room.databaseBuilder<VaultDatabase>(name = file(slot).toString()).setDriver(BundledSQLiteDriver()).build()

        override suspend fun provision(slot: VaultStorageSlot, password: SensitiveText): String {
            check(!Files.exists(file(slot)))
            val database = open(slot)
            val repo = VaultRepositoryImpl(database.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
            return try {
                repo.create(password).getOrThrow().value
            } finally {
                repo.lock()
                database.close()
            }
        }

        override suspend fun wipe(slot: VaultStorageSlot) {
            Files.deleteIfExists(file(slot))
        }

        private fun file(slot: VaultStorageSlot) = root.resolve(slot.directoryName ?: legacyDatabaseName)
    }
}
