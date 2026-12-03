package com.passvault.shared.expansion

import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.sync.LocalSyncSnapshot
import com.passvault.core.sync.LocalVaultSyncStore
import com.passvault.core.sync.PersistentSyncState
import com.passvault.core.sync.PersistentSyncStateStore
import com.passvault.core.sync.SyncCheckpoint
import com.passvault.core.sync.SyncEngine
import com.passvault.core.sync.crypto.SyncKeyHierarchy
import com.passvault.core.sync.model.DeviceRegistry
import com.passvault.core.sync.model.EnrolledDevice
import com.passvault.core.sync.model.Fields
import com.passvault.core.sync.sharing.ItemSharing
import com.passvault.core.sync.transport.SelfHostedSyncTransport
import com.passvault.core.sync.transport.SyncHttpClient
import com.passvault.feature.settings.ui.SyncProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString
import kotlin.time.Clock

internal fun createVaultSync(
    context: ExpansionContext,
    items: VaultItemRepository,
    identity: ExpansionIdentity,
    scope: CoroutineScope,
    audit: ExpansionAudit,
    http: SyncHttpClient,
): LiveSyncDevicesController {
    val store = PersistentSyncStateStore(context.directory / "sync.pvs", context.vaultId, context.crypto)
    val signer = identity.authority()
    val registry = DeviceRegistry(
        context.crypto, signer, ItemSharing(context.crypto, signer, ::SodiumAgreementKey), signer.deviceId,
    )
    val runtime = VaultSyncRuntime(context, items, identity, store, registry, http)
    return LiveSyncDevicesController(
        scope, store, context::leaseKey, context::requireCurrent, null, registry, runtime,
        context.vaultId, setOf(SyncProvider.Server),
        audit = audit, localDeviceId = identity.local.id,
    )
}

private class VaultSyncRuntime(
    private val context: ExpansionContext,
    items: VaultItemRepository,
    private val identity: ExpansionIdentity,
    private val store: PersistentSyncStateStore,
    private val registry: DeviceRegistry,
    private val http: SyncHttpClient,
) : SyncRuntimeFactory {
    private val local = RepositorySyncStore(context, items, store)

    override suspend fun withRuntime(
        state: PersistentSyncState,
        run: suspend (SyncEngine, LocalVaultSyncStore) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val config = requireNotNull(state.provider)
        val transport = SelfHostedSyncTransport(
            requireNotNull(config.endpoint), config.options.getValue(SYNC_NAMESPACE),
            config.options.getValue(SYNC_TOKEN), http,
        )
        val current = if (state.membershipHistory.isEmpty()) initialize(state) else state
        val keyring = registry.authenticateEpochs(current.membershipHistory, current.epochRoots)
        val membership = keyring.current()
        try {
            val signer = identity.signing { current.trustedPeerKeys[it] }
            val engine = SyncEngine(membership, signer, SyncKeyHierarchy(context.crypto), transport, keyring)
            run(engine, local)
        } finally {
            membership.epochRoot.fill(0)
            keyring.clear()
            if (current !== state) current.epochRoots.values.forEach { it.fill(0) }
        }
    }

    private suspend fun initialize(state: PersistentSyncState): PersistentSyncState {
        val local = identity.local
        val device = EnrolledDevice(local.id, local.id, local.agreement.toByteString().base64())
        val enrollment = registry.enroll(context.vaultId, null, device)
        val membership = registry.accept(
            enrollment, null, local.id, identity.agreement, Clock.System.now().toEpochMilliseconds(),
        )
        try {
            return context.withKey { key ->
                store.update(key) { saved ->
                    check(saved.membershipHistory.isEmpty())
                    check(saved.provider?.options == state.provider?.options)
                    saved.copy(
                        membershipHistory = listOf(enrollment.signed),
                        epochRoots = mapOf(membership.epoch to membership.epochRoot.copyOf()),
                    )
                }
            }
        } finally {
            membership.epochRoot.fill(0)
        }
    }
}

private class RepositorySyncStore(
    private val context: ExpansionContext,
    private val repository: VaultItemRepository,
    private val state: PersistentSyncStateStore,
) : LocalVaultSyncStore {
    private var generation = 0L
    private var previous: Map<String, String>? = null

    override suspend fun snapshot(): LocalSyncSnapshot {
        val records = repository.syncSnapshot(context::requireCurrent)
        if (records != previous) {
            generation++
            previous = records
        }
        val pin = context.withKey { key ->
            val stored = state.load(key)
            try {
                stored.checkpoint?.restore()
            } finally {
                stored.epochRoots.values.forEach { it.fill(0) }
            }
        }
        return LocalSyncSnapshot(generation, pin, records.mapValues { mapOf(PAYLOAD to it.value) })
    }

    override suspend fun commit(generation: Long, checkpoint: SyncCheckpoint, items: Map<String, Fields>): Boolean {
        val expected = checkNotNull(previous)
        val incoming = items.mapValues { (_, fields) ->
            require(fields.keys == setOf(PAYLOAD))
            fields.getValue(PAYLOAD)
        }
        if (generation != this.generation ||
            !repository.applySyncSnapshot(expected, incoming, context::requireCurrent)
        ) return false
        context.withKey { key ->
            state.acknowledge(key, checkpoint, emptySet()).epochRoots.values.forEach { it.fill(0) }
        }
        this.generation++
        previous = null
        return true
    }

    private companion object {
        const val PAYLOAD = "item"
    }
}
