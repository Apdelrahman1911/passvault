package com.passvault.shared.expansion

import com.passvault.core.crypto.LibsodiumCryptoEngine
import com.passvault.core.sync.LocalSyncSnapshot
import com.passvault.core.sync.LocalVaultSyncStore
import com.passvault.core.sync.PersistentSyncState
import com.passvault.core.sync.PersistentSyncStateStore
import com.passvault.core.sync.StoredSyncCheckpoint
import com.passvault.core.sync.SyncCheckpoint
import com.passvault.core.sync.SyncEngine
import com.passvault.core.sync.crypto.SyncKeyHierarchy
import com.passvault.core.sync.model.DeviceRegistry
import com.passvault.core.sync.model.EnrolledDevice
import com.passvault.core.sync.model.Enrollment
import com.passvault.core.sync.model.Fields
import com.passvault.core.sync.sharing.ItemSharing
import com.passvault.core.sync.transport.InMemorySyncTransport
import com.passvault.feature.settings.ui.SyncProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.toByteString
import okio.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LiveSyncDevicesControllerTest {
    @Test
    fun providerAndSyncStateReopenAndRevocationRotatesTheRemoteEpoch() = runTest {
        withExpansionDirectory { directory ->
            val fixture = SyncControllerFixture(directory, this)
            try {
                fixture.bootstrap()
                val controller = fixture.controller()
                controller.refresh().join()
                controller.configure(SyncProvider.Server, "https://vault.example/sync", "team").join()
                assertEquals(SyncProvider.Server, controller.state.value.provider)
                assertEquals("team", controller.status.value.namespace)
                controller.syncNow().join()
                assertEquals(SyncStatus.UpToDate, controller.status.value.status)
                assertNotNull(controller.status.value.lastSync)
                controller.pair()
                controller.state.first { it.devices.any { device -> device.id == "peer" } }
                assertEquals(2L, fixture.local.pin?.epoch)
                controller.revoke("peer")
                controller.state.first { it.devices.isEmpty() }
                assertEquals(3L, fixture.local.pin?.epoch)
                val reopened = fixture.controller()
                reopened.refresh().join()
                assertEquals(SyncProvider.Server, reopened.state.value.provider)
                assertEquals(100L, reopened.status.value.lastSync)
                assertTrue(reopened.state.value.devices.isEmpty())
                reopened.syncNow().join()
                assertEquals(SyncStatus.UpToDate, reopened.status.value.status)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun configurationRequiresAnAuthenticatedEndpointAndSafeNamespace() {
        assertTrue(validSyncEndpoint(SyncProvider.WebDav, "https://vault.example:8443/dav/path"))
        assertFalse(validSyncEndpoint(SyncProvider.Server, "http://vault.example"))
        assertFalse(validSyncEndpoint(SyncProvider.WebDav, "https://user:password@vault.example"))
        assertFalse(validSyncEndpoint(SyncProvider.Server, "https://vault.example/?token=secret"))
        assertTrue(validSyncNamespace("vault_team-1"))
        assertFalse(validSyncNamespace("../vault"))
    }
}

private class SyncControllerFixture(directory: Path, private val scope: CoroutineScope) : SyncMembershipHost {
    override val localDeviceId = "owner"
    private val crypto = LibsodiumCryptoEngine()
    private val identity = ExpansionTestIdentity()
    private val agreement = ExpansionTestAgreement(2)
    private val peer = ExpansionTestAgreement(4)
    private val transport = InMemorySyncTransport()
    private val key = ByteArray(32) { 21 }
    private val sharing = ItemSharing(crypto, identity) { ExpansionTestAgreement(3) }
    private val registry = DeviceRegistry(crypto, identity, sharing, localDeviceId)
    private val store = PersistentSyncStateStore(directory / "sync-state", "vault", crypto)
    val local = TestLocalVault()

    fun controller() = LiveSyncDevicesController(
        scope, store, { key.copyOf() }, {}, this, registry,
        SyncRuntimeFactory { state, run -> withEngine(state) { run(it, local) } },
        "vault", setOf(SyncProvider.Server), FixedClock(100L),
    )

    suspend fun bootstrap() {
        val owner = EnrolledDevice(localDeviceId, identity.fingerprint(localDeviceId),
            agreement.publicKey.toByteString().base64())
        publish(registry.enroll("vault", null, owner))
    }

    override suspend fun verifiedPairing() = EnrolledDevice(
        "peer", identity.fingerprint("peer"), peer.publicKey.toByteString().base64(),
    )

    override suspend fun publish(enrollment: Enrollment) {
        val previous = store.load(key)
        try {
            val signed = previous.membershipHistory.lastOrNull()
            val accepted = registry.accept(enrollment, signed, localDeviceId, agreement, 100L)
            try {
                val pin = local.pin
                if (pin != null) withEngine(previous) { local.pin = it.rotate(accepted, pin) }
                val next = store.update(key) {
                    it.copy(
                        membershipHistory = it.membershipHistory + enrollment.signed,
                        epochRoots = it.epochRoots + (accepted.epoch to accepted.epochRoot),
                        checkpoint = local.pin?.let(StoredSyncCheckpoint::from),
                    )
                }
                next.epochRoots.values.forEach { it.fill(0) }
            } finally {
                accepted.epochRoot.fill(0)
            }
        } finally {
            previous.epochRoots.values.forEach { it.fill(0) }
        }
    }

    private suspend inline fun withEngine(state: PersistentSyncState, block: (SyncEngine) -> Unit) {
        val membership = registry.authenticateEpochs(state.membershipHistory, state.epochRoots).current()
        try {
            block(SyncEngine(membership, identity, SyncKeyHierarchy(crypto), transport))
        } finally {
            membership.epochRoot.fill(0)
        }
    }

    fun close() = key.fill(0)
}

private class TestLocalVault : LocalVaultSyncStore {
    var pin: SyncCheckpoint? = null
    private var generation = 0L
    private var fields = mapOf("item" to mapOf("title" to "sample note"))

    override suspend fun snapshot() = LocalSyncSnapshot(generation, pin, fields)

    override suspend fun commit(generation: Long, checkpoint: SyncCheckpoint, items: Map<String, Fields>): Boolean {
        if (this.generation != generation) return false
        pin = checkpoint
        fields = items
        this.generation++
        return true
    }
}
