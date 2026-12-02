package com.passvault.core.database.multivault

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.database.item.TemplateRepository
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.database.attachment.DatabaseOnlyAttachmentLifecycleManager
import com.passvault.core.database.attachment.AttachmentLifecycleManager
import com.passvault.core.database.repository.CredentialRepositoryImpl
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.VaultId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One instance owns every Room handle it opens and delegates revocation to its vault-scoped repository. */
class MultiVaultSessionManager(
    private val crypto: CryptoEngine,
    private val openDatabase: suspend (VaultStorageSlot) -> VaultDatabase,
    private val attachments: (VaultStorageSlot, VaultDatabase, VaultRepositoryImpl) -> AttachmentLifecycleManager =
        { _, _, _ -> DatabaseOnlyAttachmentLifecycleManager },
) {
    constructor(crypto: CryptoEngine, storage: LocalVaultSlotStorage) :
        this(crypto, storage::open, storage::attachments)

    private class OpenVault(
        val database: VaultDatabase,
        val repository: VaultRepositoryImpl,
        val attachments: AttachmentLifecycleManager = DatabaseOnlyAttachmentLifecycleManager,
    )

    private val transitions = Mutex()
    private val unlocked = mutableMapOf<VaultId, OpenVault>()

    internal class Identity(val id: VaultId, val binding: String)

    internal suspend fun unlock(
        slot: VaultStorageSlot,
        expectedIdentity: String?,
        password: SensitiveText,
        expectedBinding: String?,
    ): Identity = transitions.withLock {
        val database = openDatabase(slot)
        val repository = VaultRepositoryImpl(database.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
        var admitted = false
        try {
            repository.unlock(password).getOrThrow()
            val id = repository.getMetadata().getOrThrow().id
            check(expectedIdentity == null || expectedIdentity == id.value) { "Vault identity mismatch" }
            val identity = authenticateIdentity(slot, repository, id)
            check(expectedBinding == null || identity.binding == expectedBinding) { "Vault key identity mismatch" }
            check(id !in unlocked) { "A vault with this identity is already unlocked" }
            unlocked[id] = OpenVault(database, repository, attachments(slot, database, repository))
            admitted = true
            identity
        } finally {
            if (!admitted) close(OpenVault(database, repository))
        }
    }

    internal suspend fun identify(slot: VaultStorageSlot, password: SensitiveText): Identity {
        val database = openDatabase(slot)
        val repository = VaultRepositoryImpl(database.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
        return try {
            repository.unlock(password).getOrThrow()
            authenticateIdentity(slot, repository, repository.getMetadata().getOrThrow().id)
        } finally {
            close(OpenVault(database, repository))
        }
    }

    private suspend fun authenticateIdentity(
        slot: VaultStorageSlot, repository: VaultRepositoryImpl, id: VaultId,
    ) = repository.withUnlockedSession { key ->
        val context = "passvault:catalog:v1:${slot.directoryName ?: "legacy"}:${id.value}"
        val binding = crypto.deriveSubkey(key, context).getOrThrow()
        try {
            Identity(id, kotlin.io.encoding.Base64.encode(binding))
        } finally {
            binding.fill(0)
        }
    }

    suspend fun unlockedVaults(): Set<VaultId> = transitions.withLock { unlocked.keys.toSet() }

    internal suspend fun <T> withVault(id: VaultId, block: suspend (VaultDatabase, ByteArray) -> T): T {
        val vault = transitions.withLock { checkNotNull(unlocked[id]) { "Vault is locked" } }
        return vault.repository.withUnlockedSession { key -> block(vault.database, key) }
    }

    suspend fun items(id: VaultId): VaultItemRepository {
        val vault = transitions.withLock { checkNotNull(unlocked[id]) { "Vault is locked" } }
        return itemRepository(vault, vault.attachments)
    }

    suspend fun templates(id: VaultId): TemplateRepository {
        val vault = transitions.withLock { checkNotNull(unlocked[id]) { "Vault is locked" } }
        return TemplateRepository(vault.database, vault.repository, crypto)
    }

    suspend fun duplicateItem(id: CredentialId, sourceVaultId: VaultId, targetVaultId: VaultId? = null): VaultItem {
        val source = items(sourceVaultId)
        val target = if (targetVaultId != null && targetVaultId != sourceVaultId) items(targetVaultId) else source
        return source.duplicateItem(id, target)
    }

    suspend fun search(
        vaultIds: Set<VaultId>,
        query: String,
    ): Map<VaultId, List<CredentialId>> {
        val owners = transitions.withLock {
            vaultIds.associateWith { checkNotNull(unlocked[it]) { "Vault is locked" } }
        }
        val result = owners.mapValues { (_, owner) ->
            val repository = itemRepository(owner, DatabaseOnlyAttachmentLifecycleManager)
            repository.list().let { list ->
                try {
                    list.filter { it.title.toStringUnsafe().contains(query, ignoreCase = true) }.map { it.id }
                } finally {
                    list.forEach { it.clearSensitiveValues() }
                }
            }
        }
        return transitions.withLock {
            check(owners.all { (id, owner) -> unlocked[id] === owner }) { "Vault session changed" }
            result
        }
    }

    private fun itemRepository(vault: OpenVault, attachments: AttachmentLifecycleManager): VaultItemRepository {
        val db = vault.database
        val credentials = CredentialRepositoryImpl(
            db.credentialDao(), db.folderDao(), db.tagDao(), db.attachmentDao(), db.passwordHistoryDao(),
            crypto, vault.repository, attachments,
        )
        return VaultItemRepository(db, vault.repository, crypto, credentials, attachments)
    }

    suspend fun lock(id: VaultId) = transitions.withLock {
        unlocked.remove(id)?.let { close(it) }
        Unit
    }

    suspend fun lockAll() = transitions.withLock {
        // Every owner must be revoked, even if closing an earlier database reports failure.
        var failure: Throwable? = null
        unlocked.values.forEach { vault ->
            runCatching { close(vault) }.onFailure { if (failure == null) failure = it }
        }
        unlocked.clear()
        failure?.let { throw it }
        Unit
    }

    private suspend fun close(vault: OpenVault) = withContext(NonCancellable) {
        try {
            vault.repository.lock().getOrThrow()
        } finally {
            vault.database.close()
        }
    }
}
