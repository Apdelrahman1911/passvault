package com.passvault.core.database.repository

import androidx.room.Room
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.crypto.WrappedKey
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.item.SyncCheckpointTable
import com.passvault.core.domain.model.SensitiveText
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultRemediationIntegrationTest : RepositorySecurityIntegrationFixture() {
    @Test
    fun `rotated and subsequently written rows reject a retained old password wrap`() = runTest {
        createAndUnlockVault()
        val original = sampleCredential()
        val second = sampleCredential().copy(id = com.passvault.core.domain.model.CredentialId("later"))
        val oldPassword = SensitiveText.from("correct horse battery staple")
        val newPassword = SensitiveText.from("new synthetic vault password")
        val oldMetadata = assertNotNull(database.vaultMetadataDao().get())
        val oldBytes = oldPassword.toUtf8ByteArray()
        val derived = try {
            cryptoEngine.deriveKey(
                oldBytes, oldMetadata.argon2Salt, oldMetadata.argon2OpsLimit, oldMetadata.argon2MemLimit,
            ).getOrThrow()
        } finally {
            oldBytes.fill(0)
        }
        val oldKey = try {
            VaultKeyHierarchy(cryptoEngine).unwrapVEK(
                WrappedKey(CryptoEnvelope.normalize(oldMetadata.wrappedVek), oldMetadata.vekNonce), derived.key,
            ).getOrThrow()
        } finally {
            derived.clear()
        }
        try {
            credentialRepository.save(original).getOrThrow()
            database.useWriterConnection { conn ->
                SyncCheckpointTable.write(conn, cryptoEngine, oldKey, "pre-rotation-checkpoint".encodeToByteArray())
            }
            val generation = vaultRepository.rotateMasterKeyAndPassword(
                oldPassword, newPassword, database,
            ).getOrThrow()
            assertEquals(1L, generation)
            assertTrue(vaultRepository.unlock(oldPassword).isFailure)
            vaultRepository.unlock(newPassword).getOrThrow()
            database.useWriterConnection { conn ->
                assertFails { SyncCheckpointTable.read(conn, cryptoEngine, oldKey) }
                val rekeyed = vaultRepository.withUnlockedSession { newVek ->
                    SyncCheckpointTable.read(conn, cryptoEngine, newVek)
                }
                assertEquals("pre-rotation-checkpoint", assertNotNull(rekeyed).decodeToString())
            }
            credentialRepository.save(second).getOrThrow()
            assertEquals(2, credentialRepository.getAllSummaries().getOrThrow().size)
            for (id in listOf(original.id, second.id)) {
                val row = assertNotNull(database.credentialDao().getById(id.value))
                assertFails { credentialRepository.decryptCredential(row, oldKey) }
            }
        } finally {
            oldKey.fill(0)
            original.clearSensitiveValues()
            second.clearSensitiveValues()
            oldPassword.clear()
            newPassword.clear()
        }
    }

    @Test
    fun `rekey failure after writing a row rolls back all rows and metadata`() = runTest {
        createAndUnlockVault()
        val first = sampleCredential()
        val second = sampleCredential().copy(id = com.passvault.core.domain.model.CredentialId("second"))
        val password = SensitiveText.from("correct horse battery staple")
        val replacement = SensitiveText.from("new synthetic vault password")
        var credentialEncryptions = 0
        val faultyEngine = object : CryptoEngine by cryptoEngine {
            override suspend fun encrypt(
                plaintext: ByteArray, key: ByteArray, associatedData: ByteArray?,
            ): Result<EncryptedData> {
                if (associatedData?.decodeToString()?.contains("passvault:credential:") == true) {
                    credentialEncryptions++
                    if (credentialEncryptions == 3) return Result.failure(IllegalStateException("Injected write fault"))
                }
                return cryptoEngine.encrypt(plaintext, key, associatedData)
            }
        }
        val rotating = VaultRepositoryImpl(database.vaultMetadataDao(), faultyEngine, VaultKeyHierarchy(faultyEngine))
        try {
            credentialRepository.save(first).getOrThrow()
            credentialRepository.save(second).getOrThrow()
            vaultRepository.lock().getOrThrow()
            rotating.unlock(password).getOrThrow()
            val previous = database.vaultBackupDao().getCredentials()
            val metadata = database.vaultMetadataDao().get()
            assertTrue(rotating.rotateMasterKeyAndPassword(password, replacement, database).isFailure)
            assertEquals(3, credentialEncryptions)
            assertEquals(metadata, database.vaultMetadataDao().get())
            assertEquals(previous, database.vaultBackupDao().getCredentials())
            rotating.lock().getOrThrow()
            vaultRepository.unlock(password).getOrThrow()
            assertEquals(2, credentialRepository.getAllSummaries().getOrThrow().size)
        } finally {
            rotating.lock()
            first.clearSensitiveValues()
            second.clearSensitiveValues()
            password.clear()
            replacement.clear()
        }
    }

    @Test
    fun `tampered legacy routing is rejected on list and detail`() = runTest {
        createAndUnlockVault()
        val entry = sampleCredential()
        try {
            credentialRepository.save(entry).getOrThrow()
            database.credentialDao().updateFavorite(entry.id.value, !entry.isFavorite)
            assertTrue(credentialRepository.getAllSummaries().isFailure)
            assertTrue(credentialRepository.getById(entry.id).isFailure)
        } finally {
            entry.clearSensitiveValues()
        }
    }

    @Test
    fun `password attempts survive reopening and successful unlock resets the counter`() = runTest {
        val directory = Files.createTempDirectory("passvault-password-attempts")
        val file = directory.resolve("vault.db")
        val password = SensitiveText.from("correct horse battery staple")
        val wrong = SensitiveText.from("wrong synthetic password")
        fun open() = Room.databaseBuilder<VaultDatabase>(name = file.toString())
            .setDriver(BundledSQLiteDriver()).build()
        suspend fun withDatabase(block: suspend (VaultDatabase, VaultRepositoryImpl) -> Unit) {
            val db = open()
            val repo = VaultRepositoryImpl(db.vaultMetadataDao(), cryptoEngine, VaultKeyHierarchy(cryptoEngine))
            try {
                block(db, repo)
            } finally {
                repo.lock()
                db.close()
            }
        }

        try {
            withDatabase { db, repo ->
                repo.create(password).getOrThrow()
                repo.unlock(password).getOrThrow()
                repeat(3) { assertFalse(repo.matchesMasterPassword(wrong)) }
                repo.lock().getOrThrow()
                val state = assertNotNull(db.vaultMetadataDao().passwordAttemptState())
                assertEquals(3, state.failures)
                assertTrue(state.nextAllowedAttemptEpochMs > 0)
            }
            withDatabase { db, repo ->
                assertEquals(3, db.vaultMetadataDao().passwordAttemptState()?.failures)
                repo.unlock(password).getOrThrow()
                assertNull(db.vaultMetadataDao().passwordAttemptState())
                repo.lock().getOrThrow()
            }
        } finally {
            password.clear()
            wrong.clear()
            directory.toFile().deleteRecursively()
        }
    }
}
