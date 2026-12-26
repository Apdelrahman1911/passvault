package com.passvault.shared.di

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.database.VaultDatabaseBootstrap
import com.passvault.core.database.multivault.LocalVaultSlotStorage
import com.passvault.core.database.multivault.MultiVaultSessionManager
import com.passvault.core.database.multivault.VaultCatalogRepository
import com.passvault.core.database.multivault.VaultStorageSlot
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.SessionId
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.LockReason
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.feature.health.presentation.VaultHealthSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.buffer
import okio.use
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.core.module.Module
import org.koin.dsl.koinApplication

internal const val LEGACY_VAULT_HANDLE = "legacy"

internal data class CrossSlotRotationReport(
    val rotatedSlotIds: List<String>,
    val separatePasswordSlotIds: List<String>,
    val totalSlots: Int,
)

internal class VaultSlotManager(
    private val bootstrap: (VaultStorageSlot) -> VaultDatabaseBootstrap,
    catalogDirectory: () -> Path,
    crypto: CryptoEngine,
    private val scope: CoroutineScope,
    private val slotModules: (ActiveVaultSlot) -> List<Module>,
    private val clearSensitiveState: suspend () -> Unit,
) {
    private val transitions = Mutex()
    private val current = MutableStateFlow<ActiveVaultSlot?>(null)
    private val states = MutableStateFlow<VaultSessionState>(VaultSessionState.Uninitialized)
    private val failed = MutableStateFlow(false)
    private val health = mutableMapOf<String, HealthSnapshot>()
    private var closed = false
    private val storage = LocalVaultSlotStorage(bootstrap, crypto)
    private val catalog by lazy {
        val directory = catalogDirectory()
        val path = directory / "catalog.bin"
        val key = CatalogInstallationKey(directory / "catalog.key", path, crypto)
        VaultCatalogRepository(path, crypto, key::copy, storage, MultiVaultSessionManager(crypto, storage))
    }

    val active = current.asStateFlow()
    val startupFailed = failed.asStateFlow()
    val repository = ActiveVaultRepository(states.asStateFlow()) { current.value?.repository }

    suspend fun start() = transitions.withLock {
        if (closed || current.value != null) return@withLock
        failed.value = false
        try {
            bindSelection()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed.value = true
        }
    }

    fun activeKoin(): Koin? = current.value?.takeIf { it.repository != null }?.application?.koin

    private suspend fun bindSelection() {
        val slot = withContext(Dispatchers.IO) {
            val selected = catalog.selected()?.id
            val handle = selected ?: LEGACY_VAULT_HANDLE
            val slot = if (handle == LEGACY_VAULT_HANDLE) {
                check(selected == null || storage.legacyExists()) { "Missing primary vault slot" }
                VaultStorageSlot.Legacy
            } else {
                check(handle in storage.allocatedHandles()) { "Missing selected vault slot" }
                VaultStorageSlot.restore(handle)
            }
            ActiveVaultSlot(handle, bootstrap(slot), this@VaultSlotManager)
        }
        slot.application = koinApplication { modules(slotModules(slot)) }
        states.value = VaultSessionState.Locked()
        current.value = slot
    }

    fun observe(slot: ActiveVaultSlot, repository: VaultRepositoryImpl): Job =
        scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repository.getSessionState().collect { state ->
                if (current.value === slot && state != VaultSessionState.Uninitialized) states.value = state
            }
        }

    suspend fun access(
        slot: ActiveVaultSlot,
        session: SessionId,
        operation: suspend (VaultCatalogRepository) -> Unit,
    ): Unit = transitions.withLock {
        requireCurrent(slot, session)
        withContext(Dispatchers.IO) { operation(catalog) }
        requireCurrent(slot, session)
    }

    suspend fun transition(
        slot: ActiveVaultSlot,
        session: SessionId,
        operation: suspend (VaultCatalogRepository) -> Unit,
    ) = transitions.withLock {
        val previous = requireCurrent(slot, session)
        withContext(NonCancellable) {
            // Room closes while the old repository holds its exclusive admission barrier.
            previous.lockAndRun(LockReason.Manual) {
                val retired = retire(slot)
                if (retired.isFailure) failed.value = true
                retired.getOrThrow()
            }
            val catalogResult = runCatching { withContext(Dispatchers.IO) { operation(catalog) } }
            val reopenResult = runCatching { bindSelection() }
            if (reopenResult.isFailure) failed.value = true
            reopenResult.getOrThrow()
            catalogResult.getOrThrow()
        }
    }

    suspend fun deleteVault(
        slot: ActiveVaultSlot,
        session: SessionId,
        id: String,
        password: SensitiveText,
    ) = transitions.withLock {
        val previous = requireCurrent(slot, session)
        if (id != slot.handle) {
            withContext(Dispatchers.IO) {
                catalog.verifyPassword(id, password)
                catalog.deleteWithWipe(id, password)
            }
            requireCurrent(slot, session)
            return@withLock
        }
        check(previous.matchesMasterPassword(password)) { "Invalid vault password" }
        withContext(NonCancellable) {
            previous.lockAndRun(LockReason.Manual) {
                val retired = retire(slot)
                if (retired.isFailure) failed.value = true
                retired.getOrThrow()
            }
            val catalogResult = runCatching { withContext(Dispatchers.IO) { catalog.deleteWithWipe(id, password) } }
            val reopenResult = runCatching { bindSelection() }
            if (reopenResult.isFailure) failed.value = true
            reopenResult.getOrThrow()
            catalogResult.getOrThrow()
        }
    }

    suspend fun recordHealth(slot: ActiveVaultSlot, session: SessionId, score: Int, count: Int) = transitions.withLock {
        requireCurrent(slot, session)
        health[slot.handle] = HealthSnapshot(score, count)
    }

    fun currentSession(slot: ActiveVaultSlot): SessionId? =
        (states.value as? VaultSessionState.Unlocked)?.sessionId?.takeIf { current.value === slot }

    suspend fun compareHealth(slot: ActiveVaultSlot, session: SessionId): List<VaultHealthSummary> =
        transitions.withLock {
            requireCurrent(slot, session)
            val entries = withContext(Dispatchers.IO) { catalog.list() }
            requireCurrent(slot, session)
            health.keys.retainAll(entries.map { it.id }.toSet())
            entries.mapNotNull { entry ->
                health[entry.id]?.let { VaultHealthSummary(entry.name, it.score, it.count) }
            }
        }

    suspend fun rotateCompromisedSlots(
        slot: ActiveVaultSlot,
        session: SessionId,
        currentPassword: SensitiveText,
        replacementPassword: SensitiveText,
    ): CrossSlotRotationReport = transitions.withLock {
        val activeRepository = requireCurrent(slot, session)
        val activeDb = slot.application.koin.get<com.passvault.core.database.VaultDatabase>()
        val activeAttachments = slot.application.koin.get<com.passvault.core.domain.repository.AttachmentRepository>()
            as com.passvault.core.database.attachment.AttachmentRepositoryImpl
        activeRepository.rotateMasterKeyAndPassword(
            currentPassword,
            replacementPassword,
            activeDb,
            activeAttachments,
        ).getOrThrow()
        withContext(Dispatchers.IO) { catalog.refreshIdentityBinding(slot.handle, replacementPassword) }

        val entries = withContext(Dispatchers.IO) { catalog.list() }
        val rotated = mutableListOf(slot.handle)
        val separate = mutableListOf<String>()
        for (entry in entries) {
            if (entry.id == slot.handle) continue
            val siblingSlot = if (entry.id == LEGACY_VAULT_HANDLE) {
                VaultStorageSlot.Legacy
            } else {
                VaultStorageSlot.restore(entry.id)
            }
            if (rotateSiblingSlotIfMatching(entry.id, siblingSlot, currentPassword, replacementPassword)) {
                withContext(Dispatchers.IO) { catalog.refreshIdentityBinding(entry.id, replacementPassword) }
                rotated.add(entry.id)
            } else {
                separate.add(entry.id)
            }
        }
        health.clear()
        CrossSlotRotationReport(
            rotatedSlotIds = rotated,
            separatePasswordSlotIds = separate,
            totalSlots = maxOf(entries.size, rotated.size),
        )
    }

    private suspend fun rotateSiblingSlotIfMatching(
        handle: String,
        storageSlot: VaultStorageSlot,
        currentPassword: SensitiveText,
        replacementPassword: SensitiveText,
    ): Boolean {
        val siblingBootstrap = withContext(Dispatchers.IO) { bootstrap(storageSlot) }
        val siblingHolder = ActiveVaultSlot(handle, siblingBootstrap, this)
        val siblingApp = koinApplication { modules(slotModules(siblingHolder)) }
        siblingHolder.application = siblingApp
        return try {
            val status = withContext(Dispatchers.IO) { siblingBootstrap.openAndVerify() }
            check(status is com.passvault.core.database.VaultDatabaseBootstrapResult.Ready) {
                "Sibling vault database is not ready for rotation"
            }
            val siblingRepo = siblingApp.koin.get<VaultRepositoryImpl>()
            val siblingDb = siblingApp.koin.get<com.passvault.core.database.VaultDatabase>()
            val siblingAttachments = siblingApp.koin.get<com.passvault.core.domain.repository.AttachmentRepository>()
                as com.passvault.core.database.attachment.AttachmentRepositoryImpl
            val unlocked = siblingRepo.unlock(currentPassword)
            if (unlocked.isFailure) return false
            try {
                siblingRepo.rotateMasterKeyAndPassword(
                    currentPassword,
                    replacementPassword,
                    siblingDb,
                    siblingAttachments,
                ).getOrThrow()
                true
            } finally {
                siblingRepo.lock(LockReason.Manual)
            }
        } finally {
            siblingHolder.observer?.cancel()
            siblingBootstrap.checkpointAndClose()
            siblingApp.close()
        }
    }

    private suspend fun requireCurrent(slot: ActiveVaultSlot, session: SessionId): VaultRepositoryImpl {
        val repository = checkNotNull(slot.repository)
        check(current.value === slot && repository.unlockedSessionId() == session) { "Vault session unavailable" }
        return repository
    }

    private suspend fun retire(slot: ActiveVaultSlot): Result<Unit> {
        current.value = null
        states.value = VaultSessionState.Locked(LockReason.Manual)
        slot.observer?.cancel()
        val cleanup = runCatching { clearSensitiveState() }
        val close = slot.bootstrap.checkpointAndClose()
        slot.application.close()
        return if (close.isFailure) close else cleanup
    }

    suspend fun close(): Result<Unit> = withContext(NonCancellable) {
        transitions.withLock {
            closed = true
            health.clear()
            val slot = current.value ?: return@withLock Result.success(Unit)
            val lock = slot.repository?.lock()
            val close = retire(slot)
            if (lock != null && lock.isFailure) lock else close
        }
    }

    private data class HealthSnapshot(val score: Int, val count: Int)
}

/** Ensures the active vault slot and its repository are bound for headless/cold-start services. */
internal suspend fun VaultSlotManager.ensureStartedAndBound(): Boolean {
    start()
    val slot = active.value
    return if (slot == null) {
        false
    } else if (slot.repository != null) {
        true
    } else {
        val ready = withContext(Dispatchers.IO) {
            slot.bootstrap.openAndVerify() is com.passvault.core.database.VaultDatabaseBootstrapResult.Ready
        }
        if (ready) {
            slot.application.koin.get<VaultRepositoryImpl>()
            slot.repository != null
        } else {
            false
        }
    }
}

internal class ActiveVaultSlot(
    val handle: String,
    val bootstrap: VaultDatabaseBootstrap,
    private val owner: VaultSlotManager,
) {
    lateinit var application: KoinApplication
    private val observedRepository = MutableStateFlow<VaultRepositoryImpl?>(null)
    val repository get() = observedRepository.value
    var observer: Job? = null
        private set

    fun observe(repository: VaultRepositoryImpl) {
        check(observedRepository.compareAndSet(null, repository))
        observer = owner.observe(this, repository)
    }

    fun catalogSession(session: SessionId) = LiveCatalogSession(owner, this, session)
    fun currentCatalogSession() = owner.currentSession(this)?.let(::catalogSession)
    suspend fun rotateCurrentCompromisedSlots(
        currentPassword: SensitiveText,
        replacementPassword: SensitiveText,
    ): CrossSlotRotationReport {
        val session = checkNotNull(owner.currentSession(this)) { "Vault session unavailable" }
        return owner.rotateCompromisedSlots(this, session, currentPassword, replacementPassword)
    }
}

internal class ActiveVaultRepository(
    private val states: kotlinx.coroutines.flow.StateFlow<VaultSessionState>,
    private val selected: () -> VaultRepositoryImpl?,
) : VaultRepository, VaultSessionManager {
    override fun getSessionState() = states
    override suspend fun exists() = call { exists() }
    override suspend fun getMetadata() = call { getMetadata() }
    override suspend fun create(masterPassword: SensitiveText) = call { create(masterPassword) }
    override suspend fun unlock(masterPassword: SensitiveText) = call { unlock(masterPassword) }
    override suspend fun lock(reason: LockReason) = selected()?.lock(reason) ?: Result.success(Unit)
    override suspend fun changeMasterPassword(currentPassword: SensitiveText, newPassword: SensitiveText) =
        call { changeMasterPassword(currentPassword, newPassword) }

    override suspend fun <T> withUnlockedSession(block: suspend (ByteArray) -> T): T =
        checkNotNull(selected()).withUnlockedSession(block)

    override suspend fun <T> lockAndRun(reason: LockReason, block: suspend () -> T): T =
        checkNotNull(selected()).lockAndRun(reason, block)

    override suspend fun matchesMasterPassword(candidate: SensitiveText): Boolean =
        selected()?.matchesMasterPassword(candidate) ?: false

    private suspend fun <T> call(action: suspend VaultRepositoryImpl.() -> Result<T>): Result<T> =
        selected()?.action() ?: Result.failure(IllegalStateException("Vault slot unavailable"))
}

private class CatalogInstallationKey(
    private val path: Path,
    private val catalog: Path,
    private val crypto: CryptoEngine,
) {
    suspend fun copy(): ByteArray {
        val fs = FileSystem.SYSTEM
        val metadata = fs.metadataOrNull(path)
        if (metadata != null) {
            check(metadata.isRegularFile && metadata.symlinkTarget == null && metadata.size == KEY_BYTES.toLong())
            return fs.source(path).buffer().use { source ->
                source.readByteArray(KEY_BYTES.toLong())
            }
        }
        check(!fs.exists(catalog)) { "Vault catalog key unavailable" }
        val key = crypto.generateRandom(KEY_BYTES).getOrThrow()
        val temporary = requireNotNull(path.parent) / "catalog.key.tmp"
        var delivered = false
        try {
            writeKey(fs, temporary, key)
            delivered = true
            return key
        } finally {
            if (!delivered) crypto.secureWipe(key)
        }
    }

    private fun writeKey(fs: FileSystem, temporary: Path, key: ByteArray) {
        try {
            fs.delete(temporary)
            fs.openReadWrite(temporary, mustCreate = true).use { handle ->
                handle.sink().buffer().use { sink ->
                    sink.write(key)
                    sink.flush()
                    handle.flush()
                }
            }
            fs.atomicMove(temporary, path)
        } finally {
            fs.delete(temporary)
        }
    }

    private companion object {
        const val KEY_BYTES = 32
    }
}
