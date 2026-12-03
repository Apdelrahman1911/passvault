package com.passvault.core.database.perf

import com.passvault.core.database.dao.CredentialDao
import com.passvault.core.database.entity.CredentialTagCrossRef
import com.passvault.core.database.repository.CredentialRepositoryImpl
import com.passvault.core.database.repository.RepositorySecurityIntegrationFixture
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.TotpConfiguration
import com.passvault.core.database.attachment.AttachmentRepositoryImpl
import com.passvault.core.database.attachment.LocalAttachmentBlobStore
import com.passvault.core.database.backup.VaultBackupService
import com.passvault.core.database.backup.VaultBackupStreamingTest
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.TotpCode
import com.passvault.core.domain.model.AttachmentMetadata
import com.passvault.core.otp.StandardTotpService
import com.passvault.core.otp.TotpService
import com.passvault.feature.vault.presentation.VaultViewModel
import com.passvault.feature.vault.presentation.TwoFactorCodesViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import java.nio.file.Files
import kotlin.time.Clock
import kotlin.test.assertContentEquals
import com.passvault.core.testing.TestData
import com.passvault.core.testing.benchmark
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class VaultScaleBenchmarkTest : RepositorySecurityIntegrationFixture() {
    @Test
    fun small() = runBlocking { exercise(100, 5, 10, 5) }

    @Test
    fun medium() = runBlocking { exercise(1_000, 25, 30, 50) }

    @Test
    fun large() = runBlocking { exercise(5_000, 50, 50, 100) }

    private suspend fun exercise(count: Int, folders: Int, tags: Int, codes: Int) {
        createAndUnlockVault()
        repeat(folders) { folderRepository.save(TestData.folder("f$it", "Folder $it")).getOrThrow() }
        repeat(tags) { tagRepository.save(TestData.tag("t$it", "Tag $it")).getOrThrow() }
        seed(0 until count, folders, tags, codes)
        val password = SensitiveText.from("correct horse battery staple")
        try {
            derivation(count, password)
            benchmark("unlock_and_hydrate", count, 45_000, setup = { vaultRepository.lock().getOrThrow() }) {
                vaultRepository.unlock(password).getOrThrow()
                assertEquals(count, credentialRepository.getAllSummaries().getOrThrow().size)
                assertEquals(folders, folderRepository.getAll().getOrThrow().size)
                assertEquals(tags, tagRepository.getAll().getOrThrow().size)
            }
            summaries(count)
            presentation(count, codes)
            if (count == 5_000) {
                streaming(count, password)
                seed(count until 10_000, folders, tags, codes)
                summaries(10_000)
            }
        } finally {
            password.clear()
        }
    }

    private suspend fun seed(indices: IntRange, folders: Int, tags: Int, codes: Int) {
        for (i in indices) {
            val instant = Instant.fromEpochSeconds(i.toLong())
            val credential = TestData.credential(
                id = "c$i", title = "Login $i", folderId = "f${i % folders}",
                tagIds = setOf("t${i % tags}"), password = "Synthetic!$i",
            ).copy(
                createdAt = instant, updatedAt = instant,
                totp = if (i < codes) TotpConfiguration(SensitiveText.from("JBSWY3DPEHPK3PXP")) else null,
            )
            try {
                credentialRepository.save(credential).getOrThrow()
            } finally {
                credential.clearSensitiveValues()
            }
        }
    }

    private suspend fun derivation(count: Int, password: SensitiveText) {
        val metadata = requireNotNull(database.vaultMetadataDao().get())
        assertEquals("Argon2id", metadata.argon2AlgorithmId)
        check(metadata.argon2OpsLimit >= 3 && metadata.argon2MemLimit >= 64 * 1024 * 1024)
        println("Argon2id operations=${metadata.argon2OpsLimit} bytes=${metadata.argon2MemLimit}")
        val encoded = password.toUtf8ByteArray()
        try {
            benchmark("argon2id", count, 10_000) {
                cryptoEngine.deriveKey(encoded, metadata.argon2Salt, metadata.argon2OpsLimit, metadata.argon2MemLimit)
                    .getOrThrow().clear()
            }
        } finally {
            cryptoEngine.secureWipe(encoded)
        }
    }

    private suspend fun summaries(count: Int) {
        val delegate = database.credentialDao()
        var projections = 0
        var batches = 0
        val counted = object : CredentialDao by delegate {
            override suspend fun getAllSummaries() = delegate.getAllSummaries().also { projections++ }
            override suspend fun getTagCrossRefsForCredentials(
                credentialIds: List<String>,
            ): List<CredentialTagCrossRef> {
                batches++
                return delegate.getTagCrossRefsForCredentials(credentialIds)
            }

            override suspend fun getTagCrossRefsForCredential(credentialId: String) = error("Per-row tag lookup")
        }
        val repository = CredentialRepositoryImpl(
            counted, database.folderDao(), database.tagDao(), database.attachmentDao(),
            database.passwordHistoryDao(), cryptoEngine, vaultRepository,
        )
        benchmark("summaries", count, 30_000) {
            projections = 0
            batches = 0
            assertEquals(count, repository.getAllSummaries().getOrThrow().size)
            assertEquals(1, projections)
            assertEquals((count + 899) / 900, batches)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun presentation(count: Int, codes: Int) {
        val main = StandardTestDispatcher()
        val scheduler = main.scheduler
        val standard = StandardTotpService()
        var generations = 0
        var second = 0L
        val clock = object : Clock { override fun now() = Instant.fromEpochSeconds(second) }
        val service = object : TotpService by standard {
            override fun generate(configuration: TotpConfiguration, at: Instant): Result<TotpCode> {
                generations++
                return standard.generate(configuration, at)
            }
        }
        Dispatchers.setMain(main)
        val vault = VaultViewModel(credentialRepository, folderRepository, tagRepository)
        val totp = TwoFactorCodesViewModel(credentialRepository, service, clock)
        try {
            totp.onEvent(TwoFactorCodesViewModel.TwoFactorCodesEvent.OnScreenVisible)
            withTimeout(60_000) {
                while (vault.state.value.isLoading || totp.state.value.items.size != codes) {
                    scheduler.runCurrent()
                    delay(1)
                }
            }
            benchmark("search", count, 2_000, setup = {
                vault.onEvent(VaultViewModel.VaultEvent.OnSearchDismiss)
            }) {
                vault.onEvent(VaultViewModel.VaultEvent.OnSearchQueryChanged("LOGIN ${count - 1}"))
                assertEquals(1, vault.state.value.filteredCredentials.size)
            }
            for (rollover in listOf(true, false)) {
                benchmark(if (rollover) "totp_rollover" else "totp_cached", count, 2_000) {
                    val before = generations
                    second = if (rollover) second + 30 else second + 1
                    scheduler.advanceTimeBy(1_000)
                    scheduler.runCurrent()
                    assertEquals(if (rollover) codes else 0, generations - before)
                }
            }
        } finally {
            totp.clearForLock()
            vault.clearForLock()
            Dispatchers.resetMain()
        }
    }

    private suspend fun streaming(count: Int, password: SensitiveText) {
        val root = Files.createTempDirectory(java.nio.file.Path.of("build"), "scale-")
        val backupPassword = SensitiveText.from("separate synthetic backup passphrase")
        try {
            val store = LocalAttachmentBlobStore(root.resolve("objects").toAbsolutePath().toString())
            val attachments = AttachmentRepositoryImpl(
                database.attachmentDao(), database.credentialDao(), store, cryptoEngine, vaultRepository,
            )
            for (mib in listOf(1, 4)) measureAttachment(count, mib, attachments)
            val backup = VaultBackupService(
                database.vaultBackupDao(), cryptoEngine, vaultRepository, vaultRepository,
                attachmentBlobStore = store, attachmentLifecycleManager = attachments, database = database,
            )
            val path = root.resolve("vault.pvault")
            benchmark("backup_export", count, 120_000, bytes = { Files.size(path) }) {
                backup.createBackup(backupPassword, VaultBackupStreamingTest.PathBackupSink(path)).getOrThrow()
            }
            vaultRepository.lock().getOrThrow()
            benchmark("backup_restore", count, 120_000, bytes = { Files.size(path) }, setup = {
                vaultRepository.unlock(password).getOrThrow()
            }) {
                backup.restoreBackup(VaultBackupStreamingTest.PathBackupSource(path), backupPassword).getOrThrow()
            }
            vaultRepository.unlock(password).getOrThrow()
            assertEquals(count, database.credentialDao().getAllSummaries().size)
            assertEquals(2, database.attachmentDao().getByCredential("c0").size)
        } finally {
            backupPassword.clear()
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun measureAttachment(count: Int, mib: Int, repository: AttachmentRepositoryImpl) {
        val owner = CredentialId("c0")
        val data = ByteArray(mib * 1024 * 1024) { (it % 251).toByte() }
        var metadata: AttachmentMetadata? = null
        benchmark("attachment_encrypt_${mib}MiB", count, 10_000, bytes = { data.size.toLong() }, setup = {
            metadata?.let { repository.delete(owner, it.id).getOrThrow() }
        }) {
            metadata = repository.import(owner, VaultBackupStreamingTest.ByteArrayAttachmentSource("file.bin", data))
                .getOrThrow()
        }
        var sink = VaultBackupStreamingTest.RecordingAttachmentSink()
        benchmark("attachment_decrypt_${mib}MiB", count, 10_000, bytes = { data.size.toLong() }, setup = {
            sink = VaultBackupStreamingTest.RecordingAttachmentSink()
        }) {
            repository.copyContentTo(owner, requireNotNull(metadata).id, sink).getOrThrow()
        }
        assertContentEquals(data, sink.bytes())
    }
}
