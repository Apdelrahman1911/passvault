@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.shared.expansion

import com.passvault.core.sync.LocalSyncSnapshot
import com.passvault.core.sync.LocalVaultSyncStore
import com.passvault.core.sync.PersistentSyncState
import com.passvault.core.sync.PersistentSyncStateStore
import com.passvault.core.sync.SyncEngine
import com.passvault.core.sync.SyncProviderConfiguration
import com.passvault.core.sync.SyncResult
import com.passvault.core.sync.model.ConflictDecision
import com.passvault.core.sync.model.DeviceRegistry
import com.passvault.core.sync.model.EnrolledDevice
import com.passvault.core.sync.model.Enrollment
import com.passvault.core.sync.model.ResolutionPolicy
import com.passvault.core.sync.model.resolve
import com.passvault.feature.settings.ui.SyncDevice
import com.passvault.feature.settings.ui.SyncDeviceActions
import com.passvault.feature.settings.ui.SyncDeviceState
import com.passvault.feature.settings.ui.SyncProvider
import com.passvault.feature.settings.ui.SyncResolution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Builds the authenticated platform transport from the persisted configuration and pinned membership. */
internal fun interface SyncRuntimeFactory {
    suspend fun withRuntime(state: PersistentSyncState, run: suspend (SyncEngine, LocalVaultSyncStore) -> Unit)
}

/**
 * Host owns verified pairing and recoverable publication of the successor grants and manifest.
 * Publication must rotate the engine, persist the accepted local epoch, and recover interrupted transitions.
 */
internal interface SyncMembershipHost {
    val localDeviceId: String
    val localPairingCard: String get() = ""
    val lastIssuedGrant: StateFlow<String?> get() = EMPTY_GRANT_FLOW
    fun stagePeerCard(peerCard: String) {
        error("Peer card staging is unavailable")
    }
    suspend fun ensureInitialized(state: PersistentSyncState): PersistentSyncState = state
    suspend fun verifiedPairing(): EnrolledDevice?
    suspend fun publish(enrollment: Enrollment)
    suspend fun joinWithGrant(bundle: String) {
        error("Joining via sync grant is unavailable")
    }
}

private val EMPTY_GRANT_FLOW: StateFlow<String?> = MutableStateFlow(null)

internal data class SyncDetails(
    val provider: SyncProvider = SyncProvider.Off,
    val endpoint: String = "",
    val namespace: String = "",
    val lastSync: Long? = null,
    val status: SyncStatus = SyncStatus.Idle,
) {
    override fun toString() = "SyncDetails([REDACTED])"
}

internal enum class SyncStatus { Idle, Working, UpToDate, Conflict, Failed }

internal class LiveSyncDevicesController(
    private val scope: CoroutineScope,
    private val store: PersistentSyncStateStore,
    private val leaseVaultKey: suspend () -> ByteArray,
    private val requireCurrent: suspend () -> Unit,
    private val host: SyncMembershipHost?,
    private val registry: DeviceRegistry,
    private val runtime: SyncRuntimeFactory,
    private val vaultId: String,
    providers: Set<SyncProvider>,
    private val clock: Clock = Clock.System,
    private val audit: ExpansionAudit? = null,
    private val localDeviceId: String = requireNotNull(host).localDeviceId,
    val requiresServerToken: Boolean = host == null,
) : SyncDeviceActions {
    private val supported = providers + SyncProvider.Off
    private val mutex = Mutex()
    private var conflict: ConflictProgress? = null
    private val screens = MutableStateFlow(SyncDeviceState(supported = supported))
    private val details = MutableStateFlow(SyncDetails())
    val canManageMembership = host != null
    val localPairingCard: String get() = host?.localPairingCard.orEmpty()
    val lastIssuedGrant: StateFlow<String?> get() = host?.lastIssuedGrant ?: EMPTY_GRANT_FLOW
    val state = screens.asStateFlow()
    val status = details.asStateFlow()

    fun refresh() = act { load(::display) }
    fun syncNow() = act(ExpansionEvent.SyncRun) { sync(null) }

    fun configure(
        provider: SyncProvider, endpoint: String, namespace: String, token: String = "",
    ) = act(ExpansionEvent.SyncConfigured) {
        validateConfiguration(provider, endpoint, namespace, token)
        update {
            val previous = it.provider?.options.orEmpty()
            val saved = if (provider == SyncProvider.Off) previous else previous + (SYNC_NAMESPACE to namespace)
            val options = if (token.isBlank()) saved else saved + (SYNC_TOKEN to token)
            require(!requiresServerToken || provider != SyncProvider.Server || !options[SYNC_TOKEN].isNullOrEmpty())
            val address = if (provider == SyncProvider.Off) it.provider?.endpoint else endpoint.ifBlank { null }
            if (it.checkpoint != null) {
                require(address == it.provider?.endpoint && saved[SYNC_NAMESPACE] == previous[SYNC_NAMESPACE])
            }
            it.copy(provider = SyncProviderConfiguration(provider.name, address, options))
        }
        clearConflict()
        load(::display)
    }

    private fun validateConfiguration(provider: SyncProvider, endpoint: String, namespace: String, token: String) {
        require(provider in supported)
        require(provider == SyncProvider.Off || validSyncNamespace(namespace))
        require(provider == SyncProvider.Off || validSyncEndpoint(provider, endpoint))
        require(!requiresServerToken || provider != SyncProvider.Server || namespace.length in 16..128)
        require(token.isEmpty() || token.length <= 2048 && token.all { character -> character.code in 33..126 })
    }

    override fun select(provider: SyncProvider) {
        val current = details.value
        configure(provider, current.endpoint, current.namespace)
    }

    fun pairWithCard(peerCard: String): Job {
        val membershipHost = host ?: return scope.launch {}
        return act {
            check(details.value.provider != SyncProvider.Off)
            membershipHost.stagePeerCard(peerCard)
            performPair(membershipHost)
        }
    }

    fun joinWithGrant(bundle: String): Job {
        val membershipHost = host ?: return scope.launch {}
        return act(ExpansionEvent.SyncPaired) {
            membershipHost.joinWithGrant(bundle)
            clearConflict()
            load(::display)
        }
    }

    override fun pair() {
        val membershipHost = host ?: return
        act {
            check(details.value.provider != SyncProvider.Off)
            performPair(membershipHost)
        }
    }

    private suspend fun performPair(membershipHost: SyncMembershipHost) {
        val device = membershipHost.verifiedPairing() ?: return
        load { state ->
            val current = if (state.membershipHistory.isEmpty()) {
                membershipHost.ensureInitialized(state)
            } else {
                state
            }
            val membership = current.membershipHistory.last()
            require(localDeviceId in membership.revision.active)
            try {
                membershipHost.publish(registry.enroll(membership.revision.vaultId, membership, device))
            } finally {
                if (current !== state) current.epochRoots.values.forEach { it.fill(0) }
            }
        }
        clearConflict()
        load(::display)
        audit?.record(ExpansionEvent.SyncPaired, AuditOutcome.Succeeded)
    }

    override fun revoke(id: String) {
        val host = host ?: return
        act(ExpansionEvent.SyncRevoked) {
            require(id != localDeviceId)
            load { state -> host.publish(registry.revoke(state.membershipHistory.last(), id)) }
            clearConflict()
            load(::display)
        }
    }

    override fun resolve(id: String, resolution: SyncResolution) {
        act(ExpansionEvent.SyncRun) { sync(id to resolution) }
    }

    private suspend fun sync(choice: Pair<String, SyncResolution>?) {
        check(details.value.provider != SyncProvider.Off)
        load { state ->
            runtime.withRuntime(state) { engine, local ->
                val snapshot = local.snapshot()
                requireCurrent()
                val now = clock.now().toEpochMilliseconds()
                val result = engine.sync(snapshot.checkpoint, snapshot.items, now, kinds = snapshot.recordTypes)
                val decided = if (result.conflicts.isEmpty()) result else decide(engine, snapshot, result, choice, now)
                complete(local, snapshot, decided, now)
            }
        }
    }

    private suspend fun decide(
        engine: SyncEngine,
        snapshot: LocalSyncSnapshot,
        result: SyncResult,
        choice: Pair<String, SyncResolution>?,
        now: Long,
    ): SyncResult {
        val head = requireNotNull(result.checkpoint).headHash
        val current = conflict?.takeIf { it.head == head && it.generation == snapshot.generation }
        val progress = current ?: ConflictProgress(head, snapshot.generation)
        conflict = progress
        if (current != null && choice?.first in result.conflicts.keys) {
            val (id, resolution) = requireNotNull(choice)
            progress.decisions[id] = resolution.decision()
        }
        if (progress.decisions.keys != result.conflicts.keys) return result
        val resolved = result.resolve(progress.decisions)
        return engine.sync(
            resolved.checkpoint, resolved.items, now, resolved.restored,
            snapshot.recordTypes + progress.decisions.mapNotNull { (id, decision) ->
                decision.copyId?.let { it to (snapshot.recordTypes[id] ?: return@mapNotNull null) }
            },
        )
    }

    private suspend fun complete(
        local: LocalVaultSyncStore,
        snapshot: LocalSyncSnapshot,
        result: SyncResult,
        now: Long,
    ) {
        if (result.conflicts.isNotEmpty()) {
            val head = requireNotNull(result.checkpoint).headHash
            val current = conflict?.takeIf { it.head == head && it.generation == snapshot.generation }
            val unresolved = result.conflicts.keys - current?.decisions.orEmpty().keys
            if (current == null || unresolved.isEmpty()) conflict = ConflictProgress(head, snapshot.generation)
            val id = unresolved.minOrNull() ?: result.conflicts.keys.min()
            screens.value = screens.value.copy(conflictId = id)
            details.value = details.value.copy(status = SyncStatus.Conflict)
            return
        }
        requireCurrent()
        check(local.commit(snapshot.generation, requireNotNull(result.checkpoint), result.items))
        clearConflict()
        update { state ->
            val provider = requireNotNull(state.provider)
            state.copy(provider = SyncProviderConfiguration(
                provider.provider, provider.endpoint, provider.options + (LAST_SYNC to now.toString()),
            ))
        }
        details.value = details.value.copy(status = SyncStatus.UpToDate)
        load(::display)
    }

    private fun clearConflict() {
        conflict = null
        screens.value = screens.value.copy(conflictId = null)
    }

    private fun display(state: PersistentSyncState) {
        val config = state.provider
        val provider = SyncProvider.entries.firstOrNull { it.name == config?.provider } ?: SyncProvider.Off
        val last = config?.options?.get(LAST_SYNC)?.toLongOrNull()
        val names = state.membershipHistory.lastOrNull()?.revision?.active.orEmpty()
        screens.value = screens.value.copy(
            provider = provider,
            devices = names.values.filter { it.id != localDeviceId }.sortedBy { it.id }.map { device ->
                SyncDevice(device.id, device.id, "—", "—", device.signingFingerprint)
            },
        )
        details.value = details.value.copy(
            provider = provider, endpoint = config?.endpoint.orEmpty(),
            namespace = config?.options?.get(SYNC_NAMESPACE).orEmpty(), lastSync = last,
        )
    }

    private suspend inline fun load(block: (PersistentSyncState) -> Unit) = withKey { key ->
        val state = store.load(key)
        try {
            block(state)
        } finally {
            state.epochRoots.values.forEach { it.fill(0) }
        }
    }

    private suspend fun update(transform: (PersistentSyncState) -> PersistentSyncState) = withKey { key ->
        store.update(key, transform).epochRoots.values.forEach { it.fill(0) }
    }

    private suspend inline fun <T> withKey(block: (ByteArray) -> T): T {
        requireCurrent()
        val key = leaseVaultKey()
        return try {
            block(key)
        } finally {
            key.fill(0)
        }
    }

    @Suppress("TooGenericExceptionCaught") // Transport, session, and storage errors share redacted UI feedback.
    private fun act(event: ExpansionEvent? = null, block: suspend () -> Unit): Job = scope.launch {
        mutex.withLock {
            details.value = details.value.copy(status = SyncStatus.Working)
            try {
                requireCurrent()
                block()
                event?.let { audit?.record(it, AuditOutcome.Succeeded) }
                if (details.value.status == SyncStatus.Working) {
                    details.value = details.value.copy(status = SyncStatus.Idle)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                details.value = details.value.copy(status = SyncStatus.Failed)
                event?.let { recordFailure(it) }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // An unavailable journal must not terminate the session's owner scope.
    private suspend fun recordFailure(event: ExpansionEvent) {
        try {
            audit?.record(event, AuditOutcome.Failed)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // The status already reports the failure and the journal may be unavailable after lock.
        }
    }

    private class ConflictProgress(
        val head: String,
        val generation: Long,
        val decisions: MutableMap<String, ConflictDecision> = mutableMapOf(),
    )

    private companion object {
        const val LAST_SYNC = "lastSyncMillis"
    }
}

internal fun buildLiveSyncBindings(
    controller: LiveSyncDevicesController,
): Pair<StateFlow<SyncDeviceState>, SyncDeviceActions> = controller.state to controller

internal fun validSyncNamespace(namespace: String): Boolean = Regex("[A-Za-z0-9_-]{1,128}").matches(namespace)

internal fun validSyncEndpoint(provider: SyncProvider, endpoint: String): Boolean = when (provider) {
    SyncProvider.Off -> true
    SyncProvider.Lan -> endpoint.isEmpty() || HTTPS_ENDPOINT.matches(endpoint)
    SyncProvider.Server -> HTTPS_ORIGIN.matches(endpoint)
    SyncProvider.WebDav -> HTTPS_ENDPOINT.matches(endpoint)
    else -> false
}

private val HTTPS_ORIGIN = Regex("https://[A-Za-z0-9.-]+(?::[0-9]{1,5})?/?")

private val HTTPS_ENDPOINT = Regex("https://[A-Za-z0-9.\\-]+(?::[0-9]{1,5})?(?:/[A-Za-z0-9/._~%\\-]*)?")

private fun SyncResolution.decision(): ConflictDecision = when (this) {
    SyncResolution.Local -> ConflictDecision(ResolutionPolicy.KEEP_LOCAL)
    SyncResolution.Remote -> ConflictDecision(ResolutionPolicy.KEEP_REMOTE)
    SyncResolution.Both -> ConflictDecision(ResolutionPolicy.KEEP_BOTH_COPY, copyId = Uuid.random().toString())
}

internal const val SYNC_TOKEN = "token"
internal const val SYNC_NAMESPACE = "namespace"
