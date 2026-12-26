@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.core.database.multivault

import com.passvault.core.database.backup.BackupContentSource
import com.passvault.core.database.backup.withOwnedBackupSource
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.domain.model.VaultId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.vault.VaultCatalogEntry
import com.passvault.core.domain.vault.VaultSecurityMode
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.Path

/** Slot provisioning completes durable creation before returning its authenticated identity. */
interface VaultSlotStorage {
    val legacyDatabaseName: String
    suspend fun allocatedHandles(): Set<String> = emptySet()
    suspend fun legacyExists(): Boolean
    suspend fun provision(slot: VaultStorageSlot, password: SensitiveText): String
    suspend fun wipe(slot: VaultStorageSlot)
}

@Suppress("TooManyFunctions") // One catalog serializes slot publication and session transitions.
class VaultCatalogRepository(
    path: Path,
    crypto: CryptoEngine,
    catalogKeyCopy: suspend () -> ByteArray,
    private val slots: VaultSlotStorage,
    private val sessions: MultiVaultSessionManager,
) {
    private val store = EncryptedVaultCatalog(path, crypto, catalogKeyCopy)
    private val mutex = Mutex()

    suspend fun list(): List<VaultCatalogEntry> = mutex.withLock { load().entries }

    suspend fun selected(): VaultCatalogEntry? = mutex.withLock {
        val catalog = load()
        catalog.entries.singleOrNull { it.id == catalog.selected }
    }

    suspend fun create(name: String, password: SensitiveText, mode: VaultSecurityMode): VaultCatalogEntry =
        mutex.withLock {
            require(name.isNotBlank())
            val catalog = load()
            val handle = Uuid.random().toString()
            if (mode == VaultSecurityMode.SHARED_PASSWORD) {
                catalog.entries.firstOrNull { it.securityMode == mode }?.let { existing ->
                    val reference = sessions.identify(slot(existing.id), password)
                    check(existing.vaultIdentity == null || reference.id.value == existing.vaultIdentity)
                    check(existing.identityBinding == null || reference.binding == existing.identityBinding)
                }
            }
            val allocated = slot(handle)
            val identity = slots.provision(allocated, password)
            val verified = sessions.identify(allocated, password)
            check(verified.id.value == identity)
            check(catalog.entries.none { it.vaultIdentity == identity })
            val entry = entry(handle, name, mode, identity, catalog.entries.isEmpty())
                .copy(identityBinding = verified.binding)
            store.write(catalog.copy(entries = catalog.entries + entry, selected = catalog.selected ?: handle))
            entry
        }

    suspend fun unlock(id: String, password: SensitiveText): VaultId = mutex.withLock {
        val catalog = load()
        val entry = catalog.entries.single { it.id == id }
        val verified = sessions.unlock(slot(id), entry.vaultIdentity, password, entry.identityBinding)
        val identity = verified.id
        var recorded = false
        try {
            check(catalog.entries.none { it.id != id && it.vaultIdentity == identity.value })
            val updated = entry.copy(
                vaultIdentity = identity.value,
                identityBinding = verified.binding,
                lastUnlockedAt = Clock.System.now().toEpochMilliseconds(),
            )
            store.write(catalog.copy(entries = catalog.entries.map { if (it.id == id) updated else it }))
            recorded = true
            identity
        } finally {
            if (!recorded) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { sessions.lock(identity) }
        }
    }

    suspend fun orphanedHandles(): Set<String> = mutex.withLock {
        val catalog = load()
        val activeHandles = (catalog.entries + catalog.retired).map { it.id }.toSet()
        slots.allocatedHandles() - activeHandles
    }

    suspend fun recover(handle: String, name: String, password: SensitiveText): VaultCatalogEntry = mutex.withLock {
        require(name.isNotBlank())
        val catalog = load()
        check(handle in slots.allocatedHandles() && (catalog.entries + catalog.retired).none { it.id == handle })
        val identity = sessions.identify(slot(handle), password)
        check(catalog.entries.none { it.vaultIdentity == identity.id.value })
        val recovered = entry(
            handle, name, VaultSecurityMode.INDEPENDENT_PASSWORD, identity.id.value, catalog.entries.isEmpty(),
        ).copy(identityBinding = identity.binding)
        store.write(catalog.copy(entries = catalog.entries + recovered, selected = catalog.selected ?: handle))
        recovered
    }

    /** Publish a verified restore atomically. The prior slot remains available through activateRecovery(). */
    suspend fun restoreBackup(
        source: BackupContentSource,
        backupPassword: SensitiveText,
        restoredPassword: SensitiveText,
        name: String,
        replaceHandle: String? = null,
    ): VaultCatalogEntry = withOwnedBackupSource(source) { owned ->
        mutex.withLock {
            require(name.isNotBlank())
            val restorer = requireNotNull(slots as? BackupSlotStorage)
            val catalog = load()
            val prior = replaceHandle?.let { handle -> catalog.entries.single { it.id == handle } }
            val handle = Uuid.random().toString()
            val destination = slot(handle)
            restorer.restore(destination, owned, backupPassword, restoredPassword)
            val restored = sessions.identify(destination, restoredPassword)
            val others = catalog.entries.filterNot { it.id == replaceHandle }
            check(others.none { it.vaultIdentity == restored.id.value })
            val entry = entry(
                handle, name, VaultSecurityMode.INDEPENDENT_PASSWORD, restored.id.value,
                prior?.isDefault ?: others.isEmpty(),
            ).copy(identityBinding = restored.binding)
            sessions.lockAll()
            store.write(
                catalog.copy(
                    entries = others + entry, selected = handle, retired = catalog.retired + listOfNotNull(prior),
                ),
            )
            entry
        }
    }

    suspend fun recoverySlots(): List<VaultCatalogEntry> = mutex.withLock { load().retired }

    suspend fun activateRecovery(handle: String, replaceHandle: String, password: SensitiveText) = mutex.withLock {
        val catalog = load()
        val recovery = catalog.retired.single { it.id == handle }
        val identity = sessions.identify(slot(handle), password)
        check(recovery.vaultIdentity == null || recovery.vaultIdentity == identity.id.value)
        check(recovery.identityBinding == null || recovery.identityBinding == identity.binding)
        val current = catalog.entries.single { it.id == replaceHandle }
        val others = catalog.entries - current
        check(others.none { it.vaultIdentity == identity.id.value })
        sessions.lockAll()
        store.write(catalog.copy(
            entries = others + recovery.copy(isDefault = current.isDefault, vaultIdentity = identity.id.value,
                identityBinding = identity.binding),
            selected = handle, retired = catalog.retired - recovery + current,
        ))
    }

    private fun slot(handle: String) =
        if (handle == LEGACY) VaultStorageSlot.Legacy else VaultStorageSlot.restore(handle)

    suspend fun rename(id: String, name: String) {
        require(name.isNotBlank())
        update(id) { it.copy(name = name) }
    }

    suspend fun changeIconColor(id: String, iconKey: String, colorToken: String) =
        update(id) { it.copy(iconKey = iconKey, colorToken = colorToken) }

    suspend fun switch(id: String) = mutex.withLock {
        val catalog = load()
        check(catalog.entries.any { it.id == id })
        if (catalog.selected != id) {
            sessions.lockAll()
            store.write(catalog.copy(selected = id))
        }
    }

    suspend fun verifyPassword(id: String, password: SensitiveText) = mutex.withLock {
        val catalog = load()
        val entry = catalog.entries.single { it.id == id }
        val identity = sessions.identify(slot(id), password)
        check(entry.vaultIdentity == null || entry.vaultIdentity == identity.id.value)
        check(entry.identityBinding == null || entry.identityBinding == identity.binding)
    }

    suspend fun refreshIdentityBinding(id: String, password: SensitiveText) = mutex.withLock {
        val catalog = load()
        val entry = catalog.entries.singleOrNull { it.id == id } ?: return@withLock
        val identity = sessions.identify(slot(id), password)
        check(entry.vaultIdentity == null || entry.vaultIdentity == identity.id.value)
        val updated = entry.copy(vaultIdentity = identity.id.value, identityBinding = identity.binding)
        store.write(catalog.copy(entries = catalog.entries.map { if (it.id == id) updated else it }))
    }

    suspend fun deleteWithWipe(id: String, password: SensitiveText) = mutex.withLock {
        val catalog = load()
        val removed = catalog.entries.single { it.id == id }
        val identity = sessions.identify(slot(id), password)
        check(removed.vaultIdentity == null || removed.vaultIdentity == identity.id.value)
        check(removed.identityBinding == null || removed.identityBinding == identity.binding)
        sessions.lockAll()
        val remaining = catalog.entries.filterNot { it.id == id }.mapIndexed { index, entry ->
            if (removed.isDefault) entry.copy(isDefault = index == 0) else entry
        }
        val next = catalog.copy(
            entries = remaining,
            selected = if (id == catalog.selected) remaining.firstOrNull()?.id else catalog.selected,
            pendingWipes = listOf(removed),
        )
        store.write(next)
        finishWipes(next)
        Unit
    }

    suspend fun lockAll() = sessions.lockAll()

    private suspend fun update(id: String, transform: (VaultCatalogEntry) -> VaultCatalogEntry) = mutex.withLock {
        val catalog = load()
        check(catalog.entries.any { it.id == id })
        store.write(catalog.copy(entries = catalog.entries.map { if (it.id == id) transform(it) else it }))
    }

    private suspend fun load(): CatalogDocument {
        val catalog = finishWipes(store.read())
        if ((catalog.entries + catalog.retired).none { it.id == LEGACY } && slots.legacyExists()) {
            val legacy = entry(LEGACY, "Default", VaultSecurityMode.SHARED_PASSWORD, null, true)
            val adopted = catalog.copy(
                entries = listOf(legacy) + catalog.entries.map { it.copy(isDefault = false) },
                selected = catalog.selected ?: LEGACY,
            )
            store.write(adopted)
            return adopted
        }
        return catalog
    }

    private suspend fun finishWipes(document: CatalogDocument): CatalogDocument {
        if (document.pendingWipes.isEmpty()) return document
        document.pendingWipes.forEach {
            slots.wipe(if (it.id == LEGACY) VaultStorageSlot.Legacy else VaultStorageSlot.restore(it.id))
        }
        return document.copy(pendingWipes = emptyList()).also { store.write(it) }
    }

    private fun entry(
        handle: String,
        name: String,
        mode: VaultSecurityMode,
        identity: String?,
        default: Boolean,
    ) = VaultCatalogEntry(
        id = handle, name = name, iconKey = "vault", colorToken = "default",
        createdAt = Clock.System.now().toEpochMilliseconds(), lastUnlockedAt = null,
        databaseFileName = slots.legacyDatabaseName, attachmentRootName = "attachments",
        isDefault = default, securityMode = mode, autoLockTimeoutMinutes = DEFAULT_TIMEOUT,
        biometricEnabled = false, vaultIdentity = identity,
    )

    private companion object {
        const val LEGACY = "legacy"
        const val DEFAULT_TIMEOUT = 5
    }
}
