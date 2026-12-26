package com.passvault.shared.expansion

import androidx.room.useReaderConnection
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.SodiumRuntime
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.VaultDatabaseBootstrap
import com.passvault.core.database.attachment.DatabaseOnlyAttachmentLifecycleManager
import com.passvault.core.database.createDatabaseBootstrap
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.database.multivault.VaultStorageSlot
import com.passvault.core.database.repository.CredentialRepositoryImpl
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.security.VaultUiSecurityCoordinator
import com.passvault.core.sync.PersistentSyncStateStore
import com.passvault.core.sync.model.SyncGrantBundle
import com.passvault.core.sync.transport.InMemorySyncTransport
import com.passvault.core.sync.transport.SyncHttpClient
import com.passvault.feature.settings.ui.SyncProvider
import com.passvault.feature.settings.ui.SyncResolution
import com.passvault.shared.di.ExpansionSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okio.Path
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class VaultSyncMultiDeviceTest {
    @Test
    fun twoRoomDevicesPairSyncResolveConflictRecoverAtomicCheckpointAndEnforceRevocation() = runTest {
        SodiumRuntime.ensureInitialized()
        val tempRoot = Files.createTempDirectory("pv-multidevice-sync-")
        val previousHome = System.getProperty("user.home")
        System.setProperty("user.home", tempRoot.toString())
        val transport = InMemorySyncTransport()
        var nowMillis = 1_700_000_000_000L
        val clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(nowMillis)
        }
        val deviceA = DeviceHarness.create(tempRoot.resolve("device-a"), this, transport, clock)
        val deviceB = DeviceHarness.create(tempRoot.resolve("device-b"), this, transport, clock)
        try {
            val namespace = "team_namespace_123456"
            deviceA.controller.configure(SyncProvider.Server, "https://sync.example", namespace, "tok-a").join()
            deviceB.controller.configure(SyncProvider.Server, "https://sync.example", namespace, "tok-b").join()

            val noteA = pairAndInitialSync(deviceA, deviceB) { nowMillis += 1_000L }
            verifyAtomicCheckpointAndRekey(deviceB)
            verifyConflictResolutionAndRevocation(deviceA, deviceB, noteA.id) { nowMillis += 1_000L }
        } finally {
            deviceA.close()
            deviceB.close()
            System.setProperty("user.home", previousHome)
            tempRoot.toFile().deleteRecursively()
        }
    }

    private suspend fun pairAndInitialSync(
        deviceA: DeviceHarness,
        deviceB: DeviceHarness,
        tick: () -> Unit,
    ): VaultItem {
        val noteA = deviceA.createNote("Alpha note", "Initial body A")
        deviceA.controller.syncNow().join()
        assertEquals(SyncStatus.UpToDate, deviceA.controller.status.value.status)

        tick()
        deviceA.controller.pairWithCard(deviceB.controller.localPairingCard).join()
        assertEquals(1, deviceA.controller.state.value.devices.size)
        assertEquals(deviceB.identity.local.id, deviceA.controller.state.value.devices.single().id)
        val grantBundle = assertNotNull(deviceA.controller.lastIssuedGrant.value)

        tick()
        deviceB.controller.joinWithGrant(grantBundle).join()
        deviceB.controller.syncNow().join()
        assertEquals(SyncStatus.UpToDate, deviceB.controller.status.value.status)
        assertEquals(setOf(noteA.id), deviceB.activeItemIds())
        return noteA
    }

    private suspend fun verifyAtomicCheckpointAndRekey(deviceB: DeviceHarness) {
        val dbCheckpoint = assertNotNull(deviceB.items.readSyncCheckpoint {})
        assertTrue(dbCheckpoint.isNotEmpty())
        deviceB.clearFileCheckpoint()
        val recoveredPin = assertNotNull(deviceB.reopenStore().readCommittedCheckpoint())
        assertEquals(2L, recoveredPin.epoch)

        deviceB.rotateMasterPassword("Rotated-Master-Pass!99")
        assertNotNull(deviceB.items.readSyncCheckpoint {})
    }

    private suspend fun verifyConflictResolutionAndRevocation(
        deviceA: DeviceHarness,
        deviceB: DeviceHarness,
        noteId: CredentialId,
        tick: () -> Unit,
    ) {
        tick()
        deviceA.updateNote(noteId, "Alpha note A-edit", "Body from A")
        deviceA.controller.syncNow().join()
        assertEquals(SyncStatus.UpToDate, deviceA.controller.status.value.status)

        tick()
        deviceB.updateNote(noteId, "Alpha note B-edit", "Body from B")
        deviceB.controller.syncNow().join()
        assertEquals(SyncStatus.Conflict, deviceB.controller.status.value.status)
        val conflictId = assertNotNull(deviceB.controller.state.value.conflictId)

        tick()
        deviceB.controller.resolve(conflictId, SyncResolution.Both)
        deviceB.waitUntilIdleOrUpToDate()
        assertEquals(SyncStatus.UpToDate, deviceB.controller.status.value.status)
        assertEquals(2, deviceB.activeItemIds().size)

        tick()
        deviceA.controller.syncNow().join()
        assertEquals(SyncStatus.UpToDate, deviceA.controller.status.value.status)
        assertEquals(2, deviceA.activeItemIds().size)

        tick()
        deviceA.controller.revoke(deviceB.identity.local.id)
        deviceA.waitUntilDevicesEmpty()
        deviceA.createNote("Post-revocation secret", "Epoch 3 only")
        tick()
        deviceA.controller.syncNow().join()
        assertEquals(SyncStatus.UpToDate, deviceA.controller.status.value.status)

        tick()
        deviceB.controller.syncNow().join()
        assertEquals(SyncStatus.Failed, deviceB.controller.status.value.status)
        assertEquals(2, deviceB.activeItemIds().size)
    }

    @Test
    fun rotateMasterKeyAndPasswordRekeysRoomSyncCheckpointAndRejectsOldVek() = runTest {
        SodiumRuntime.ensureInitialized()
        val tempRoot = Files.createTempDirectory("pv-rekey-checkpoint-")
        val previousHome = System.getProperty("user.home")
        System.setProperty("user.home", tempRoot.toString())
        val transport = InMemorySyncTransport()
        var nowMillis = 1_700_000_000_000L
        val clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(nowMillis)
        }
        val deviceA = DeviceHarness.create(tempRoot.resolve("device-a"), this, transport, clock)
        val deviceB = DeviceHarness.create(tempRoot.resolve("device-b"), this, transport, clock)
        try {
            val namespace = "rekey_namespace_123456"
            deviceA.controller.configure(SyncProvider.Server, "https://sync.example", namespace, "tok-a").join()
            deviceB.controller.configure(SyncProvider.Server, "https://sync.example", namespace, "tok-b").join()
            pairAndInitialSync(deviceA, deviceB) { nowMillis += 1_000L }

            val oldVek = deviceB.context.withKey { it.copyOf() }
            try {
                // Rotate BOTH VEK and master password via VaultRepositoryImpl.rotateMasterKeyAndPassword.
                deviceB.rotateMasterKeyAndPassword("Rotated-Vek-Pass!99")
                val checkpointAfterRekey = assertNotNull(deviceB.items.readSyncCheckpoint {})
                assertTrue(checkpointAfterRekey.isNotEmpty())
                // Confirm the old VEK can no longer decrypt the rekeyed sync_checkpoint_state row.
                assertFails { readRawCheckpointWithVek(deviceB, oldVek) }
            } finally {
                oldVek.fill(0)
            }
        } finally {
            deviceA.close()
            deviceB.close()
            System.setProperty("user.home", previousHome)
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun joinWithGrantRejectsAuthorityTakeoverEpochRollbackAndUnverifiedPeerKeys() = runTest {
        SodiumRuntime.ensureInitialized()
        val tempRoot = Files.createTempDirectory("pv-grant-hardening-")
        val previousHome = System.getProperty("user.home")
        System.setProperty("user.home", tempRoot.toString())
        val transport = InMemorySyncTransport()
        val rogueTransport = InMemorySyncTransport()
        var nowMillis = 1_700_000_000_000L
        val clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(nowMillis)
        }
        val deviceA = DeviceHarness.create(tempRoot.resolve("device-a"), this, transport, clock)
        val deviceB = DeviceHarness.create(tempRoot.resolve("device-b"), this, transport, clock)
        val deviceC = DeviceHarness.create(tempRoot.resolve("device-c"), this, transport, clock)
        val rogueAuthority = DeviceHarness.create(tempRoot.resolve("rogue"), this, rogueTransport, clock)
        try {
            val namespace = "hardening_namespace_1234"
            deviceA.controller.configure(SyncProvider.Server, "https://sync.example", namespace, "tok-a").join()
            deviceB.controller.configure(SyncProvider.Server, "https://sync.example", namespace, "tok-b").join()
            rogueAuthority.controller.configure(SyncProvider.Server, "https://sync.example", namespace, "tok-r").join()

            // Epoch 2: A pairs B.
            deviceA.controller.pairWithCard(deviceB.controller.localPairingCard).join()
            val grantEpoch2 = assertNotNull(deviceA.controller.lastIssuedGrant.value)

            // 1) Unverified peer key injected into peerKeys must fail closed before joining.
            deviceB.controller.joinWithGrant(tamperGrantPeerKeys(grantEpoch2)).join()
            assertEquals(SyncStatus.Failed, deviceB.controller.status.value.status)

            // B joins cleanly at epoch 2.
            deviceB.controller.joinWithGrant(grantEpoch2).join()
            assertEquals(SyncStatus.Idle, deviceB.controller.status.value.status)
            assertEquals(2, deviceB.readStoredState().membershipHistory.size)

            // Advance A's lineage to epoch 3 (pair C) and commit epoch 3 history on B.
            nowMillis += 1_000L
            deviceA.controller.pairWithCard(deviceC.controller.localPairingCard).join()
            deviceB.advanceMembershipHistory(deviceA.readStoredState().membershipHistory)
            assertEquals(3, deviceB.readStoredState().membershipHistory.size)

            // 2) Replaying cryptographically valid older epoch-2 grant must fail (no rollback).
            deviceB.controller.joinWithGrant(grantEpoch2).join()
            assertEquals(SyncStatus.Failed, deviceB.controller.status.value.status)
            assertEquals(3, deviceB.readStoredState().membershipHistory.size)

            // 3) Rogue authority trying to take over B's active lineage must fail.
            rogueAuthority.controller.pairWithCard(deviceB.controller.localPairingCard).join()
            val rogueGrant = assertNotNull(rogueAuthority.controller.lastIssuedGrant.value)
            deviceB.controller.joinWithGrant(rogueGrant).join()
            assertEquals(SyncStatus.Failed, deviceB.controller.status.value.status)
            assertEquals(
                deviceA.identity.authority().deviceId,
                deviceB.readStoredState().provider?.options?.get("authorityId"),
            )
        } finally {
            deviceA.close()
            deviceB.close()
            deviceC.close()
            rogueAuthority.close()
            System.setProperty("user.home", previousHome)
            tempRoot.toFile().deleteRecursively()
        }
    }

    private fun tamperGrantPeerKeys(bundleBase64: String): String {
        val parsed = SyncGrantBundle.decodeBase64(bundleBase64)
        return SyncGrantBundle(
            vaultId = parsed.vaultId,
            authorityId = parsed.authorityId,
            authorityPublicKey = parsed.authorityPublicKey,
            endpoint = parsed.endpoint,
            namespace = parsed.namespace,
            membershipHistory = parsed.membershipHistory,
            grant = parsed.grant,
            peerKeys = parsed.peerKeys + ("unverified-rogue-peer" to ByteArray(32) { 7 }),
        ).encodeBase64()
    }
}

private class DeviceHarness(
    val dir: Path,
    private val bootstrap: VaultDatabaseBootstrap,
    val database: VaultDatabase,
    private val vault: VaultRepositoryImpl,
    val items: VaultItemRepository,
    val context: ExpansionContext,
    val identity: ExpansionIdentity,
    val controller: LiveSyncDevicesController,
    private var currentPassword: String,
) {
    suspend fun createNote(title: String, body: String): VaultItem {
        val t = SensitiveText.from(title)
        val b = SensitiveText.from(body)
        return try {
            items.create(VaultItem(CredentialId(""), "", t, ItemPayload.SecureNote(b), createdAt = 0, updatedAt = 0))
        } finally {
            t.clear()
            b.clear()
        }
    }

    suspend fun updateNote(id: CredentialId, title: String, body: String) {
        val current = assertNotNull(items.get(id))
        val t = SensitiveText.from(title)
        val b = SensitiveText.from(body)
        try {
            items.update(current.copy(title = t, body = ItemPayload.SecureNote(b)))
        } finally {
            current.clearSensitiveValues()
            t.clear()
            b.clear()
        }
    }

    suspend fun activeItemIds(): Set<CredentialId> =
        items.listSummariesPage(limit = 50).items.map { it.id }.toSet()

    suspend fun clearFileCheckpoint() {
        val store = PersistentSyncStateStore(dir / "sync.pvs", context.vaultId, context.crypto)
        context.withKey { key ->
            store.update(key) { it.copy(checkpoint = null) }.epochRoots.values.forEach { it.fill(0) }
        }
    }

    fun reopenStore(): RepositorySyncStore =
        RepositorySyncStore(context, items, PersistentSyncStateStore(dir / "sync.pvs", context.vaultId, context.crypto))

    suspend fun rotateMasterPassword(nextPassword: String) {
        val old = SensitiveText.from(currentPassword)
        val fresh = SensitiveText.from(nextPassword)
        try {
            vault.changeMasterPassword(old, fresh).getOrThrow()
            currentPassword = nextPassword
        } finally {
            old.clear()
            fresh.clear()
        }
    }

    suspend fun rotateMasterKeyAndPassword(nextPassword: String) {
        val old = SensitiveText.from(currentPassword)
        val fresh = SensitiveText.from(nextPassword)
        try {
            vault.rotateMasterKeyAndPassword(old, fresh, database).getOrThrow()
            vault.unlock(fresh).getOrThrow()
            currentPassword = nextPassword
        } finally {
            old.clear()
            fresh.clear()
        }
    }

    suspend fun readStoredState(): com.passvault.core.sync.PersistentSyncState {
        val store = PersistentSyncStateStore(dir / "sync.pvs", context.vaultId, context.crypto)
        return context.withKey { key -> store.load(key) }.also { state ->
            state.epochRoots.values.forEach { it.fill(0) }
        }
    }

    suspend fun waitUntilIdleOrUpToDate() {
        controller.status.first { it.status == SyncStatus.UpToDate || it.status == SyncStatus.Failed }
    }

    suspend fun waitUntilDevicesEmpty() {
        controller.state.first { it.devices.isEmpty() }
        controller.status.first { it.status != SyncStatus.Working }
    }

    suspend fun close() {
        identity.close()
        bootstrap.checkpointAndClose()
    }

    companion object {
        private val unusedHttp = SyncHttpClient { error("InMemorySyncTransport is used") }

        suspend fun create(
            dirPath: java.nio.file.Path,
            scope: CoroutineScope,
            transport: InMemorySyncTransport,
            clock: Clock,
        ): DeviceHarness {
            Files.createDirectories(dirPath)
            val crypto = DesktopCryptoEngine()
            val bootstrap = createDatabaseBootstrap(VaultStorageSlot.allocate())
            val database = bootstrap.database()
            val vault = VaultRepositoryImpl(database.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
            val password = "Initial-Master-Pass!42"
            val secret = SensitiveText.from(password)
            val vaultId: String
            val sessionId = try {
                vaultId = vault.create(secret).getOrThrow().value
                vault.unlock(secret).getOrThrow()
            } finally {
                secret.clear()
            }
            val credentials = CredentialRepositoryImpl(
                database.credentialDao(),
                database.folderDao(),
                database.tagDao(),
                database.attachmentDao(),
                database.passwordHistoryDao(),
                crypto,
                vault,
                DatabaseOnlyAttachmentLifecycleManager,
            )
            val items = VaultItemRepository(
                database, vault, crypto, credentials, DatabaseOnlyAttachmentLifecycleManager, clock = clock,
            )
            val okioDir = dirPath.toString().toPath()
            val context = ExpansionContext(
                vaultId = vaultId,
                directory = okioDir,
                crypto = crypto,
                coordinator = VaultUiSecurityCoordinator(),
                session = ExpansionSession(vault, sessionId),
                keys = vault,
            )
            val identity = ExpansionIdentity.load(context)
            val controller = createVaultSync(
                context = context,
                items = items,
                identity = identity,
                scope = scope,
                audit = null,
                http = unusedHttp,
                clock = clock,
                transportFactory = { transport },
            )
            return DeviceHarness(okioDir, bootstrap, database, vault, items, context, identity, controller, password)
        }
    }
}

private suspend fun DeviceHarness.advanceMembershipHistory(
    history: List<com.passvault.core.sync.model.SignedMembership>,
) {
    val store = PersistentSyncStateStore(dir / "sync.pvs", context.vaultId, context.crypto)
    context.withKey { key ->
        store.update(key) { it.copy(membershipHistory = history) }.epochRoots.values.forEach { it.fill(0) }
    }
}

private suspend fun readRawCheckpointWithVek(device: DeviceHarness, vek: ByteArray): ByteArray? =
    device.database.useReaderConnection { conn ->
        var row: Pair<ByteArray, ByteArray>? = null
        conn.usePrepared("SELECT nonce, payload FROM sync_checkpoint_state WHERE slot = 1") { stmt ->
            if (stmt.step()) {
                row = stmt.getBlob(0) to stmt.getBlob(1)
            }
        }
        row?.let { (nonce, payload) ->
            val subkey = device.context.crypto.deriveSubkey(vek, "sync-checkpoint:v1", 32).getOrThrow()
            val normalized = CryptoEnvelope.normalize(payload)
            try {
                device.context.crypto.decrypt(
                    normalized, nonce, subkey, "passvault:sync-checkpoint:v1".encodeToByteArray(),
                ).getOrThrow()
            } finally {
                subkey.fill(0)
                normalized.fill(0)
            }
        }
    }
