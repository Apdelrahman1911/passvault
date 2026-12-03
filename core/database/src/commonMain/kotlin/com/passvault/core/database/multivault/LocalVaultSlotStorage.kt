package com.passvault.core.database.multivault

import com.passvault.core.database.attachment.AttachmentRepositoryImpl
import com.passvault.core.database.attachment.LocalAttachmentBlobStore
import com.passvault.core.database.backup.PortablePasskeyBackupAdapter
import com.passvault.core.database.backup.BackupContentSource
import com.passvault.core.database.backup.VaultBackupService
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.database.item.TemplateRepository
import com.passvault.core.database.attachment.AttachmentStorageKind
import com.passvault.core.database.attachment.requireStableStorageKind
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.MasterPasswordPolicy
import com.passvault.core.database.repository.CredentialRepositoryImpl
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.VaultDatabaseBootstrap
import com.passvault.core.database.VaultDatabaseBootstrapResult
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.model.SensitiveText
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.use

/** Uses the platform bootstrap's private roots, including the original legacy filenames. */
class LocalVaultSlotStorage(
    private val bootstrap: (VaultStorageSlot) -> VaultDatabaseBootstrap,
    private val crypto: CryptoEngine,
    private val fs: FileSystem = FileSystem.SYSTEM,
    private val passkeys: (VaultDatabase, VaultRepositoryImpl) -> PortablePasskeyBackupAdapter? = { _, _ -> null },
) : VaultSlotStorage, BackupSlotStorage {
    override val legacyDatabaseName: String
        get() = bootstrap(VaultStorageSlot.Legacy).slotStorage().database.name

    override suspend fun legacyExists(): Boolean = bootstrap(VaultStorageSlot.Legacy).slotStorage().databaseExists()

    override suspend fun allocatedHandles(): Set<String> {
        val legacy = bootstrap(VaultStorageSlot.Legacy).slotStorage()
        val parent = requireNotNull(legacy.database.parent)
        return fs.list(parent).mapNotNull { path ->
            val handle = path.name.removePrefix("vault-")
            val slot = runCatching { VaultStorageSlot.restore(handle) }.getOrNull()
            val metadata = fs.metadata(path)
            handle.takeIf {
                slot?.directoryName == path.name && metadata.isDirectory && metadata.symlinkTarget == null &&
                    fs.metadataOrNull(path / legacy.database.name)?.isRegularFile == true
            }
        }.toSet()
    }

    suspend fun open(slot: VaultStorageSlot): VaultDatabase {
        val gate = bootstrap(slot)
        check(gate.slotStorage().databaseExists()) { "Missing vault database" }
        var delivered = false
        return try {
            check(gate.openAndVerify() == VaultDatabaseBootstrapResult.Ready)
            gate.database().also { delivered = true }
        } finally {
            if (!delivered) gate.close()
        }
    }

    override suspend fun provision(slot: VaultStorageSlot, password: SensitiveText): String {
        require(slot.directoryName != null)
        val gate = bootstrap(slot)
        val storage = gate.slotStorage()
        val parent = requireNotNull(storage.database.parent)
        check(!storage.databaseExists() && fs.metadataOrNull(storage.attachmentRoot) == null)
        // A failed provisioning attempt remains discoverable and cannot be overwritten by a retry.
        fs.openReadWrite(parent / "allocated", mustCreate = true).use { it.flush() }
        return try {
            check(gate.openAndVerify() == VaultDatabaseBootstrapResult.Ready)
            val repository = VaultRepositoryImpl(gate.database().vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
            try {
                repository.create(password).getOrThrow().value
            } finally {
                withContext(NonCancellable) { repository.lock().getOrThrow() }
            }
        } finally {
            gate.close()
        }
    }

    internal fun attachments(slot: VaultStorageSlot, database: VaultDatabase, repo: VaultRepositoryImpl) =
        AttachmentRepositoryImpl(
            database.attachmentDao(), database.credentialDao(),
            LocalAttachmentBlobStore(bootstrap(slot).slotStorage().attachmentRoot.toString()), crypto, repo,
        )

    override suspend fun restore(
        slot: VaultStorageSlot,
        source: BackupContentSource,
        backupPassword: SensitiveText,
        vaultPassword: SensitiveText,
    ) {
        val temporary = temporaryRestorePassword()
        try {
            provision(slot, temporary)
            var verified = false
            try {
                restoreAndVerify(slot, source, backupPassword, vaultPassword, temporary)
                verified = true
            } finally {
                if (!verified) withContext(NonCancellable) { wipe(slot) }
            }
        } finally {
            temporary.clear()
        }
    }

    internal suspend fun temporaryRestorePassword(): SensitiveText {
        repeat(MAX_TEMP_PASSWORD_ATTEMPTS) {
            val randomBytes = crypto.generateRandom(TEMP_PASSWORD_LENGTH).getOrThrow()
            val chars = CharArray(TEMP_PASSWORD_LENGTH)
            try {
                for (index in chars.indices) {
                    chars[index] = TEMP_PASSWORD_ALPHABET[randomBytes[index].toInt() and TEMP_PASSWORD_ALPHABET_MASK]
                }
                val candidate = SensitiveText.from(chars)
                if (MasterPasswordPolicy.accepts(candidate)) return candidate
                candidate.clear()
            } finally {
                crypto.secureWipe(randomBytes)
                chars.fill('\u0000')
            }
        }
        error("Unable to generate a policy-compliant temporary restore password")
    }

    private suspend fun restoreAndVerify(
        slot: VaultStorageSlot, source: BackupContentSource, backupPassword: SensitiveText,
        vaultPassword: SensitiveText, temporary: SensitiveText,
    ) {
        val db = open(slot)
        val repo = VaultRepositoryImpl(db.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
        val blobStore = LocalAttachmentBlobStore(bootstrap(slot).slotStorage().attachmentRoot.toString())
        val files = AttachmentRepositoryImpl(db.attachmentDao(), db.credentialDao(), blobStore, crypto, repo)
        val adapter = passkeys(db, repo)
        val backups = VaultBackupService(db.vaultBackupDao(), crypto, repo, repo, attachmentBlobStore = blobStore,
            attachmentLifecycleManager = files, database = db, passkeyAdapter = adapter)
        try {
            repo.unlock(temporary).getOrThrow()
            backups.restoreBackup(source, backupPassword).getOrThrow()
            repo.unlock(vaultPassword).getOrThrow()
            val legacy = CredentialRepositoryImpl(db.credentialDao(), db.folderDao(), db.tagDao(), db.attachmentDao(),
                db.passwordHistoryDao(), crypto, repo, files)
            val items = VaultItemRepository(db, repo, crypto, legacy, files)
            items.verifyAll()
            TemplateRepository(db, repo, crypto).verifyAll()
            verifyAttachmentObjects(db, files)
            adapter?.verifyRestoredRecords()
        } finally {
            withContext(NonCancellable) {
                try {
                    repo.lock().getOrThrow()
                } finally {
                    db.close()
                }
            }
        }
    }

    private suspend fun verifyAttachmentObjects(database: VaultDatabase, files: AttachmentRepositoryImpl) {
        var after = ""
        while (true) {
            val page = database.vaultBackupDao().getAttachmentPage(after, 4)
            if (page.isEmpty()) return
            for (row in page) {
                if (row.requireStableStorageKind() == AttachmentStorageKind.MANAGED) {
                    files.verify(CredentialId(row.credentialId), AttachmentId(row.id)).getOrThrow()
                }
            }
            after = page.last().id
        }
    }

    override suspend fun wipe(slot: VaultStorageSlot) {
        val storage = bootstrap(slot).slotStorage()
        val parent = requireNotNull(storage.database.parent)
        // The legacy parent also contains unrelated installation state. Delete only vault-owned names.
        for (suffix in listOf("-wal", "-shm", "-journal", "")) {
            fs.delete(parent / (storage.database.name + suffix))
        }
        deleteTree(storage.attachmentRoot)
        storage.recoveryPaths.forEach(::deleteTree)
        if (slot.directoryName != null) fs.delete(parent / "allocated")
    }

    private fun deleteTree(path: Path) {
        val metadata = fs.metadataOrNull(path) ?: return
        if (metadata.symlinkTarget == null && metadata.isDirectory) {
            fs.list(path).forEach(::deleteTree)
        }
        fs.delete(path)
    }

    private companion object {
        // 32-character alphabet across 4 classes (mask 0x1F = zero modulo bias, 120 bits of entropy at length 24).
        private const val TEMP_PASSWORD_ALPHABET = "bcdfghjkmnpqrvxyBCDFGHJK2689#%*+"
        private const val TEMP_PASSWORD_ALPHABET_MASK = 0x1F
        private const val TEMP_PASSWORD_LENGTH = 24
        private const val MAX_TEMP_PASSWORD_ATTEMPTS = 64
    }
}
