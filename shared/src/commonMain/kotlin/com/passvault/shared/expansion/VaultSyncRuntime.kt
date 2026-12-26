package com.passvault.shared.expansion

import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.sync.LocalSyncSnapshot
import com.passvault.core.sync.LocalVaultSyncStore
import com.passvault.core.sync.PersistentSyncState
import com.passvault.core.sync.PersistentSyncStateStore
import com.passvault.core.sync.StoredSyncCheckpoint
import com.passvault.core.sync.SyncCheckpoint
import com.passvault.core.sync.SyncEngine
import com.passvault.core.sync.SyncProviderConfiguration
import com.passvault.core.sync.crypto.SyncKeyHierarchy
import com.passvault.core.sync.model.DeviceRegistry
import com.passvault.core.sync.model.EnrolledDevice
import com.passvault.core.sync.model.Enrollment
import com.passvault.core.sync.model.Fields
import com.passvault.core.sync.model.SyncGrantBundle
import com.passvault.core.sync.sharing.ItemSharing
import com.passvault.core.sync.transport.SelfHostedSyncTransport
import com.passvault.core.sync.transport.SyncHttpClient
import com.passvault.core.sync.transport.SyncTransport
import com.passvault.feature.settings.ui.SyncProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString
import kotlin.time.Clock

internal fun createVaultSync(
    context: ExpansionContext,
    items: VaultItemRepository,
    identity: ExpansionIdentity,
    scope: CoroutineScope,
    audit: ExpansionAudit?,
    http: SyncHttpClient,
    clock: Clock = Clock.System,
    transportFactory: ((SyncProviderConfiguration) -> SyncTransport)? = null,
): LiveSyncDevicesController {
    val store = PersistentSyncStateStore(context.directory / "sync.pvs", context.vaultId, context.crypto)
    val authority = identity.authority()
    val registry = DeviceRegistry(
        context.crypto, authority, ItemSharing(context.crypto, authority, ::SodiumAgreementKey), authority.deviceId,
    )
    val resolvedTransport: (SyncProviderConfiguration) -> SyncTransport = transportFactory ?: { config ->
        SelfHostedSyncTransport(
            requireNotNull(config.endpoint),
            config.options.getValue(SYNC_NAMESPACE),
            config.options.getValue(SYNC_TOKEN),
            http,
        )
    }
    val localStore = RepositorySyncStore(context, items, store)
    val runtime = VaultSyncRuntime(context, identity, store, registry, localStore, clock, resolvedTransport)
    val host = VaultSyncMembershipHost(context, items, identity, store, registry, runtime, localStore, clock)
    return LiveSyncDevicesController(
        scope = scope,
        store = store,
        leaseVaultKey = context::leaseKey,
        requireCurrent = context::requireCurrent,
        host = host,
        registry = registry,
        runtime = runtime,
        vaultId = context.vaultId,
        providers = setOf(SyncProvider.Server),
        clock = clock,
        audit = audit,
        localDeviceId = identity.local.id,
        requiresServerToken = true,
    )
}

private class VaultSyncRuntime(
    private val context: ExpansionContext,
    private val identity: ExpansionIdentity,
    private val store: PersistentSyncStateStore,
    private val ownerRegistry: DeviceRegistry,
    private val local: RepositorySyncStore,
    private val clock: Clock,
    private val transportFactory: (SyncProviderConfiguration) -> SyncTransport,
) : SyncRuntimeFactory {
    override suspend fun withRuntime(
        state: PersistentSyncState,
        run: suspend (SyncEngine, LocalVaultSyncStore) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val config = requireNotNull(state.provider)
        val transport = transportFactory(config)
        val current = if (state.membershipHistory.isEmpty()) initialize(state) else state
        val activeRegistry = registryFor(current)
        val keyring = activeRegistry.authenticateEpochs(current.membershipHistory, current.epochRoots)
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

    fun registryFor(state: PersistentSyncState): DeviceRegistry {
        val authorityId = state.provider?.options?.get(SYNC_AUTHORITY_ID)
        val ownAuthorityId = identity.authority().deviceId
        if (authorityId == null || authorityId == ownAuthorityId) return ownerRegistry
        val pinnedPub = requireNotNull(state.trustedPeerKeys[authorityId]) {
            "Missing pinned sync authority public key"
        }
        val verifier = VerifyOnlyDeviceIdentity(pinnedPub)
        require(verifier.deviceId == authorityId) { "Pinned sync authority key fingerprint mismatch" }
        return DeviceRegistry(
            context.crypto, verifier, ItemSharing(context.crypto, verifier, ::SodiumAgreementKey), authorityId,
        )
    }

    suspend fun initialize(state: PersistentSyncState): PersistentSyncState {
        val localPeer = identity.local
        val device = EnrolledDevice(localPeer.id, localPeer.id, localPeer.agreement.toByteString().base64())
        val enrollment = ownerRegistry.enroll(context.vaultId, null, device)
        val membership = ownerRegistry.accept(
            enrollment, null, localPeer.id, identity.agreement, clock.now().toEpochMilliseconds(),
        )
        try {
            return context.withKey { key ->
                store.update(key) { saved ->
                    check(saved.membershipHistory.isEmpty())
                    check(saved.provider?.options == state.provider?.options)
                    saved.copy(
                        membershipHistory = listOf(enrollment.signed),
                        epochRoots = mapOf(membership.epoch to membership.epochRoot.copyOf()),
                        trustedPeerKeys = saved.trustedPeerKeys + (localPeer.id to localPeer.signing.copyOf()),
                    )
                }
            }
        } finally {
            membership.epochRoot.fill(0)
        }
    }
}

private class VaultSyncMembershipHost(
    private val context: ExpansionContext,
    private val items: VaultItemRepository,
    private val identity: ExpansionIdentity,
    private val store: PersistentSyncStateStore,
    private val ownerRegistry: DeviceRegistry,
    private val runtime: VaultSyncRuntime,
    private val localStore: RepositorySyncStore,
    private val clock: Clock,
) : SyncMembershipHost {
    override val localDeviceId: String = identity.local.id
    override val localPairingCard: String = identity.local.card

    private val _lastIssuedGrant = MutableStateFlow<String?>(null)
    override val lastIssuedGrant: StateFlow<String?> = _lastIssuedGrant.asStateFlow()

    private var stagedPeer: ExpansionPeer? = null
    private var publishingPeer: ExpansionPeer? = null

    override fun stagePeerCard(peerCard: String) {
        val parsed = ExpansionPeer.parse(peerCard)
        require(parsed.id != localDeviceId) { "Cannot pair a device with itself" }
        stagedPeer = parsed
    }

    override suspend fun ensureInitialized(state: PersistentSyncState): PersistentSyncState =
        if (state.membershipHistory.isEmpty()) runtime.initialize(state) else state

    override suspend fun verifiedPairing(): EnrolledDevice? {
        val peer = stagedPeer ?: return null
        stagedPeer = null
        publishingPeer = peer
        return EnrolledDevice(peer.id, peer.id, peer.agreement.toByteString().base64())
    }

    override suspend fun publish(enrollment: Enrollment) {
        val paired = publishingPeer
        publishingPeer = null
        val now = clock.now().toEpochMilliseconds()
        val previous = context.withKey { key -> store.load(key) }
        try {
            val existingAuthority = previous.provider?.options?.get(SYNC_AUTHORITY_ID)
            val ownAuthority = identity.authority()
            require(existingAuthority == null || existingAuthority == ownAuthority.deviceId) {
                "Only the vault sync authority can enroll or revoke devices"
            }
            val accepted = ownerRegistry.accept(
                enrollment, previous.membershipHistory.lastOrNull(), localDeviceId, identity.agreement, now,
            )
            try {
                val rotatedPin = rotateCheckpointIfPresent(previous, accepted)
                val updated = persistPublishedState(enrollment, accepted, paired, rotatedPin)
                try {
                    if (paired != null) emitGrantBundle(ownAuthority.deviceId, enrollment, updated, paired)
                } finally {
                    updated.epochRoots.values.forEach { it.fill(0) }
                }
            } finally {
                accepted.epochRoot.fill(0)
            }
        } finally {
            previous.epochRoots.values.forEach { it.fill(0) }
        }
    }

    private suspend fun persistPublishedState(
        enrollment: Enrollment,
        accepted: com.passvault.core.sync.model.SyncMembership,
        paired: ExpansionPeer?,
        rotatedPin: SyncCheckpoint?,
    ): PersistentSyncState = context.withKey { key ->
        store.update(key) { saved ->
            val nextKeys = if (paired != null) {
                saved.trustedPeerKeys + (paired.id to paired.signing.copyOf())
            } else {
                saved.trustedPeerKeys
            }
            saved.copy(
                membershipHistory = saved.membershipHistory + enrollment.signed,
                epochRoots = saved.epochRoots + (accepted.epoch to accepted.epochRoot.copyOf()),
                trustedPeerKeys = nextKeys + (localDeviceId to identity.local.signing.copyOf()),
                checkpoint = rotatedPin?.let(StoredSyncCheckpoint::from) ?: saved.checkpoint,
            )
        }
    }

    private fun emitGrantBundle(
        authorityId: String,
        enrollment: Enrollment,
        updated: PersistentSyncState,
        paired: ExpansionPeer,
    ) {
        val activeIds = enrollment.signed.revision.active.keys
        val peerKeys = updated.trustedPeerKeys
            .filterKeys { it in activeIds }
            .mapValues { (_, pub) -> pub.copyOf() }
        val bundle = SyncGrantBundle(
            vaultId = enrollment.signed.revision.vaultId,
            authorityId = authorityId,
            authorityPublicKey = identity.authorityPublicKey,
            endpoint = updated.provider?.endpoint,
            namespace = updated.provider?.options?.get(SYNC_NAMESPACE),
            membershipHistory = updated.membershipHistory,
            grant = enrollment.grants.getValue(paired.id),
            peerKeys = peerKeys,
        )
        _lastIssuedGrant.value = bundle.encodeBase64()
    }

    private suspend fun rotateCheckpointIfPresent(
        previous: PersistentSyncState,
        accepted: com.passvault.core.sync.model.SyncMembership,
    ): SyncCheckpoint? {
        val currentPin = localStore.readCommittedCheckpoint(previous)
        return when {
            currentPin == null -> null
            previous.provider?.endpoint.isNullOrBlank() -> currentPin
            else -> {
                var rotated: SyncCheckpoint? = null
                runtime.withRuntime(previous) { engine, _ ->
                    rotated = engine.rotate(accepted, currentPin)
                }
                val finalPin = requireNotNull(rotated)
                val encoded = StoredSyncCheckpoint.from(finalPin).encode()
                try {
                    items.writeSyncCheckpoint(encoded, context::requireCurrent)
                } finally {
                    encoded.fill(0)
                }
                finalPin
            }
        }
    }

    override suspend fun joinWithGrant(bundle: String) {
        val parsed = SyncGrantBundle.decodeBase64(bundle)
        val peerRegistry = verifyGrantBundle(parsed)
        val latest = parsed.membershipHistory.last()
        val predecessor = parsed.membershipHistory.dropLast(1).lastOrNull()
        val enrollment = Enrollment(latest, mapOf(localDeviceId to parsed.grant))
        val accepted = peerRegistry.accept(
            enrollment, predecessor, localDeviceId, identity.agreement, clock.now().toEpochMilliseconds(),
        )
        try {
            val saved = context.withKey { key ->
                store.update(key) { current ->
                    validateLineageContinuity(current, parsed)
                    val mergedProvider = mergeProviderConfig(current.provider, parsed)
                    current.copy(
                        membershipHistory = parsed.membershipHistory,
                        epochRoots = current.epochRoots + (accepted.epoch to accepted.epochRoot.copyOf()),
                        trustedPeerKeys = current.trustedPeerKeys + parsed.peerKeys +
                            (localDeviceId to identity.local.signing.copyOf()) +
                            (parsed.authorityId to parsed.authorityPublicKey.copyOf()),
                        provider = mergedProvider,
                    )
                }
            }
            saved.epochRoots.values.forEach { it.fill(0) }
        } finally {
            accepted.epochRoot.fill(0)
        }
    }

    private fun verifyGrantBundle(parsed: SyncGrantBundle): DeviceRegistry {
        val verifier = VerifyOnlyDeviceIdentity(parsed.authorityPublicKey)
        require(verifier.deviceId == parsed.authorityId) { "Authority key does not match authority id" }
        require(parsed.membershipHistory.isNotEmpty()) { "Grant bundle lacks membership history" }
        require(parsed.membershipHistory.all { it.revision.vaultId == parsed.vaultId }) {
            "Grant bundle contains inconsistent vault ids"
        }
        val peerRegistry = DeviceRegistry(
            context.crypto, verifier, ItemSharing(context.crypto, verifier, ::SodiumAgreementKey), parsed.authorityId,
        )
        parsed.membershipHistory.forEachIndexed { idx, signed ->
            peerRegistry.verify(signed, parsed.membershipHistory.getOrNull(idx - 1))
        }
        require(localDeviceId in parsed.membershipHistory.last().revision.active) {
            "Local device is not active in grant bundle"
        }
        val enrolledFingerprints = buildMap {
            parsed.membershipHistory.forEach { signed ->
                signed.revision.active.forEach { (id, device) -> put(id, device.signingFingerprint) }
            }
        }
        parsed.peerKeys.forEach { (id, pubKey) ->
            val expectedFingerprint = requireNotNull(enrolledFingerprints[id]) {
                "Grant bundle includes unverified peer key for $id"
            }
            require(pubKey.toByteString().sha256().hex() == expectedFingerprint) {
                "Peer key fingerprint mismatch for $id"
            }
        }
        return peerRegistry
    }

    private fun validateLineageContinuity(current: PersistentSyncState, parsed: SyncGrantBundle) {
        if (current.membershipHistory.isEmpty()) return
        require(current.membershipHistory.first().revision.vaultId == parsed.vaultId) {
            "Vault is already joined to a different sync lineage"
        }
        val pinnedAuthority = current.provider?.options?.get(SYNC_AUTHORITY_ID)
        require(!pinnedAuthority.isNullOrBlank() && pinnedAuthority == parsed.authorityId) {
            "Sync authority cannot be replaced for an active lineage"
        }
        require(parsed.membershipHistory.size >= current.membershipHistory.size) {
            "Grant bundle membership history cannot roll back"
        }
        require(
            current.membershipHistory.indices.all { idx ->
                parsed.membershipHistory[idx].hash == current.membershipHistory[idx].hash
            },
        ) { "Grant bundle membership history diverges from pinned lineage" }
    }

    private fun mergeProviderConfig(
        existing: SyncProviderConfiguration?,
        bundle: SyncGrantBundle,
    ): SyncProviderConfiguration {
        val options = existing?.options.orEmpty().toMutableMap()
        options[SYNC_AUTHORITY_ID] = bundle.authorityId
        val bundleNamespace = bundle.namespace
        if (SYNC_NAMESPACE !in options && !bundleNamespace.isNullOrBlank()) {
            options[SYNC_NAMESPACE] = bundleNamespace
        }
        val endpoint = existing?.endpoint ?: bundle.endpoint
        val providerName = existing?.provider ?: SyncProvider.Server.name
        return SyncProviderConfiguration(providerName, endpoint, options)
    }
}

internal class RepositorySyncStore(
    private val context: ExpansionContext,
    private val repository: VaultItemRepository,
    private val state: PersistentSyncStateStore,
) : LocalVaultSyncStore {
    private var generation = 0L
    private var previous: Map<String, String>? = null

    suspend fun readCommittedCheckpoint(fallbackState: PersistentSyncState? = null): SyncCheckpoint? {
        val dbBytes = repository.readSyncCheckpoint(context::requireCurrent)
        return when {
            dbBytes != null -> try {
                StoredSyncCheckpoint.decode(dbBytes).restore()
            } finally {
                dbBytes.fill(0)
            }
            fallbackState != null -> fallbackState.checkpoint?.restore()
            else -> context.withKey { key ->
                val stored = state.load(key)
                try {
                    stored.checkpoint?.restore()
                } finally {
                    stored.epochRoots.values.forEach { it.fill(0) }
                }
            }
        }
    }

    override suspend fun snapshot(): LocalSyncSnapshot {
        val records = repository.syncSnapshot(context::requireCurrent)
        if (records != previous) {
            generation++
            previous = records
        }
        val pin = readCommittedCheckpoint()
        return LocalSyncSnapshot(generation, pin, records.mapValues { mapOf(PAYLOAD to it.value) })
    }

    override suspend fun commit(generation: Long, checkpoint: SyncCheckpoint, items: Map<String, Fields>): Boolean {
        val expected = checkNotNull(previous)
        val incoming = items.mapValues { (_, fields) ->
            require(fields.keys == setOf(PAYLOAD))
            fields.getValue(PAYLOAD)
        }
        val applied = if (generation != this.generation) {
            false
        } else {
            val encodedCheckpoint = StoredSyncCheckpoint.from(checkpoint).encode()
            try {
                repository.applySyncSnapshot(expected, incoming, encodedCheckpoint, context::requireCurrent)
            } finally {
                encodedCheckpoint.fill(0)
            }
        }
        if (applied) {
            context.withKey { key ->
                state.acknowledge(key, checkpoint, emptySet()).epochRoots.values.forEach { it.fill(0) }
            }
            this.generation++
            previous = null
        }
        return applied
    }

    private companion object {
        const val PAYLOAD = "item"
    }
}

internal const val SYNC_AUTHORITY_ID = "authorityId"
