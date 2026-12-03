package com.passvault.core.sync

import com.passvault.core.sync.crypto.JcaAgreementKey
import com.passvault.core.sync.crypto.JcaDeviceIdentity
import com.passvault.core.sync.crypto.ManifestCodec
import com.passvault.core.sync.model.DeviceRegistry
import com.passvault.core.sync.model.EnrolledDevice
import com.passvault.core.sync.model.SyncDeltaOperation
import com.passvault.core.sync.model.SyncMembership
import com.passvault.core.sync.model.SyncVaultManifest
import com.passvault.core.sync.sharing.FileShareConsumptionStore
import com.passvault.core.sync.sharing.ItemSharing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.toByteString
import okio.Path.Companion.toOkioPath
import java.nio.file.Files
import java.security.KeyPairGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class PersistentSyncTest {
    private val fixture = Fixture()

    @Test
    fun retainedPeerBridgesTwoRotationsAndRejectsRevokedAuthor() = runBlocking {
        val ids = listOf("alice", "bob", "charlie")
        val signing = ids.associateWith { KeyPairGenerator.getInstance("Ed25519").generateKeyPair() }
        val agreement = ids.associateWith { JcaAgreementKey() }
        fun identity(id: String) = JcaDeviceIdentity(id, signing.getValue(id)) { signing[it]?.public }
        fun device(id: String) = EnrolledDevice(id, assertNotNull(identity(id).fingerprint(id)),
            agreement.getValue(id).publicKey.toByteString().base64())
        val authority = identity("alice")
        val shares = ItemSharing(fixture.crypto, authority, ::JcaAgreementKey)
        val registry = DeviceRegistry(fixture.crypto, authority, shares, "alice")
        val first = registry.enroll("vault", null, device("alice"))
        val second = registry.enroll("vault", first.signed, device("bob"))
        val third = registry.enroll("vault", second.signed, device("charlie"))
        val fourth = registry.revoke(third.signed, "charlie")
        val chain = listOf(first, second, third, fourth)
        val aliceKey = agreement.getValue("alice")
        val bobRing = registry.acceptEpochs(chain, "bob", agreement.getValue("bob"), 1)
        val e2 = registry.accept(second, first.signed, "alice", aliceKey, 1)
        val e3 = registry.accept(third, second.signed, "alice", aliceKey, 1)
        val e4 = registry.accept(fourth, third.signed, "alice", aliceKey, 1)
        fun engine(group: SyncMembership) = SyncEngine(group, authority, fixture.keys, fixture.store)
        val writer = engine(e2)
        val before = mapOf("item" to mapOf("title" to "base"))
        val remote = mapOf("item" to mapOf("title" to "next"))
        val pin = assertNotNull(writer.sync(null, before, 1).checkpoint)
        val changed = assertNotNull(writer.sync(pin, remote, 2).checkpoint)
        val rotation = writer.rotate(e3, changed)
        val latest = engine(e3).rotate(e4, rotation)
        val bob = SyncEngine(bobRing.current(), identity("bob"), fixture.keys, fixture.store, bobRing)
        assertEquals(remote, bob.sync(pin, before, 3).items)

        val headKey = "passvault_shared_head_v1"
        val original = assertNotNull(fixture.store.getManifest(headKey))
        val untrusted = SyncVaultManifest(
            epoch = 4, manifestRevision = latest.revision + 1, author = "charlie", vector = mapOf("charlie" to 1L),
            activeDevices = e4.active, revokedDevices = e4.revoked, objects = emptyMap(), tombstones = emptyMap(),
            previousHash = latest.headHash,
        )
        val bytes = ManifestCodec(e4, identity("charlie"), fixture.keys).encode(untrusted)
        fixture.store.putManifest(headKey, bytes, original.etag)
        assertFails { bob.sync(latest, remote, 4) }
        Unit
    }

    @Test
    fun checkpointAndQueueSurviveRestartAndAuthenticate() = runBlocking {
        val dir = Files.createTempDirectory("pv-sync-state")
        try {
            val path = dir.resolve("state").toOkioPath()
            val key = fixture.crypto.generateMasterKey().getOrThrow()
            fun store() = PersistentSyncStateStore(path, "vault", fixture.crypto)
            val fields = mapOf("password" to "test-private")
            val change = PendingSyncChange("unique", "item", SyncDeltaOperation.UPSERT_ITEM, fields)
            store().enqueue(key, change)
            store().enqueue(key, change)
            val restarted = store()
            assertEquals(fields, restarted.load(key).pendingChanges.single().fields)
            val pin = SyncCheckpoint(1, 1, "head", mapOf("item" to fields))
            restarted.acknowledge(key, pin, setOf(change.changeId))
            val restored = store().load(key)
            assertEquals(pin.base, restored.checkpoint?.restore()?.base)
            assertEquals(emptyList(), restored.pendingChanges)
            val file = dir.resolve("state")
            val bytes = Files.readAllBytes(file)
            assertFalse("test-private" in bytes.decodeToString())
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            Files.write(file, bytes)
            assertFails { store().load(key) }
        } finally {
            dir.toFile().deleteRecursively()
        }
        Unit
    }

    @Test
    fun onlyOneSharedReceiptSurvivesConcurrentOpenAndRestart() = runBlocking {
        val dir = Files.createTempDirectory("pv-share-receipts")
        try {
            val sender = ItemSharing(fixture.crypto, fixture.identity("alice"), ::JcaAgreementKey)
            val recipient = JcaAgreementKey()
            val fields = mapOf("name" to "test")
            assertFails { sender.seal(fields, fields.keys, recipient.publicKey, 10) { false } }
            val envelope = sender.seal(fields, fields.keys, recipient.publicKey, 10) {
                it.contentEquals(recipient.publicKey)
            }
            fun store() = FileShareConsumptionStore(dir.toOkioPath())
            assertFails { sender.open(envelope, recipient, 10, { true }, store()) }
            val results = List(2) {
                async(Dispatchers.IO) { runCatching { sender.open(envelope, recipient, 9, { true }, store()) } }
            }.awaitAll()
            assertEquals(listOf(fields), results.mapNotNull { it.getOrNull() })
            assertFails { sender.open(envelope, recipient, 9, { true }, store()) }
        } finally {
            dir.toFile().deleteRecursively()
        }
        Unit
    }
}
