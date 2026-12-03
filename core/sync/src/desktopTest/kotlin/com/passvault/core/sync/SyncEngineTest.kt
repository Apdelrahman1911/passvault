package com.passvault.core.sync

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.sync.crypto.AttachmentChunks
import com.passvault.core.sync.crypto.JcaAgreementKey
import com.passvault.core.sync.crypto.JcaDeviceIdentity
import com.passvault.core.sync.crypto.ObjectContext
import com.passvault.core.sync.crypto.SyncWire
import com.passvault.core.sync.crypto.SyncKeyHierarchy
import com.passvault.core.sync.model.ResolutionPolicy
import com.passvault.core.sync.model.SyncDeltaOperation
import com.passvault.core.sync.model.SyncMembership
import com.passvault.core.sync.model.SyncVaultManifest
import com.passvault.core.sync.model.resolve
import com.passvault.core.sync.p2p.LanChannel
import com.passvault.core.sync.p2p.LanPairingSession
import com.passvault.core.sync.p2p.LanSyncPeerTransport
import com.passvault.core.sync.sharing.EncryptedShareEnvelope
import com.passvault.core.sync.sharing.ItemSharing
import com.passvault.core.sync.transport.InMemorySyncTransport
import com.passvault.core.sync.transport.digest
import okio.ByteString.Companion.toByteString
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

internal class Fixture {
    val crypto = DesktopCryptoEngine()
    val keys = SyncKeyHierarchy(crypto)
    private val pairs = listOf("alice", "bob").associateWith {
        KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    }
    val group = SyncMembership("vault", 1, ByteArray(32) { 42 }, pairs.keys, emptySet())
    val store = InMemorySyncTransport()
    fun identity(id: String) = JcaDeviceIdentity(id, pairs.getValue(id)) { pairs[it]?.public }
    fun engine(id: String) = SyncEngine(group, identity(id), keys, store)
}

class SyncEngineTest {
    private val f = Fixture()
    private val a = f.engine("alice")
    private val b = f.engine("bob")
    private val initial = mapOf("item" to mapOf("name" to "a", "password" to "secret"))

    @Test fun readsLegacyHeadAndConcealsSignerOnNextWrite() = runBlocking {
        val old = SyncVaultManifest(epoch = 1, manifestRevision = 1, author = "alice",
            vector = mapOf("alice" to 1L), activeDevices = f.group.active, revokedDevices = emptySet(),
            objects = emptyMap(), tombstones = emptyMap(), previousHash = null)
        val ctx = ObjectContext("vault", "manifest", 1, SyncDeltaOperation.UPSERT_FOLDER)
        val ciphertext = f.keys.encrypt(f.keys.manifestKey(f.group.epochRoot), ctx, SyncWire.encode(old)).bytes
        val signature = f.identity("alice").sign("passvault/manifest/sign/v1/vault/1/${ciphertext.digest()}"
            .encodeToByteArray())
        val legacy = SyncWire.encode(mapOf("author" to "alice", "body" to ciphertext.toByteString().base64(),
            "signature" to signature.toByteString().base64()))
        val head = "passvault_shared_head_v1"
        f.store.putManifest(head, legacy, null)
        val pin = a.sync(null, emptyMap(), 1).checkpoint
        assertEquals(1L, requireNotNull(pin).revision)
        a.sync(pin, initial, 2)
        val wire = requireNotNull(f.store.getManifest(head)).bytes
        assertFalse(wire.decodeToString().contains("alice"))
        assertEquals(initial, b.sync(pin, emptyMap(), 3).items)
    }

    @Test fun offlineMergeAndDelete() = runBlocking {
        val base = a.sync(null, initial, 1)
        val other = b.sync(null, emptyMap(), 2)
        a.sync(base.checkpoint, mapOf("item" to initial.getValue("item") + ("name" to "b")), 3)
        val changed = mapOf("item" to initial.getValue("item") + ("password" to "next"))
        val merged = b.sync(other.checkpoint, changed, 4)
        assertEquals(mapOf("name" to "b", "password" to "next"), merged.items["item"])
        a.sync(merged.checkpoint, emptyMap(), 5)
        assertTrue(b.sync(merged.checkpoint, merged.items, 6).items.isEmpty())
        assertTrue(b.sync(other.checkpoint, changed, 7).conflicts.containsKey("item"))
    }

    @Test fun overlappingEditsAndResolution() = runBlocking {
        val pin = a.sync(null, initial, 1).checkpoint
        val left = mapOf("item" to mapOf("password" to "one"))
        val right = mapOf("item" to mapOf("password" to "two"))
        a.sync(pin, left, 2)
        val result = b.sync(pin, right, 3)
        val conflict = result.conflicts.getValue("item")
        assertEquals(right["item"], conflict.resolve(ResolutionPolicy.KEEP_LOCAL).primary)
        assertEquals(left["item"], conflict.resolve(ResolutionPolicy.KEEP_REMOTE).primary)
        val both = conflict.resolve(ResolutionPolicy.KEEP_BOTH_COPY)
        assertEquals(left["item"], both.primary)
        assertEquals(right["item"], both.copy)
        val manual = conflict.resolve(ResolutionPolicy.MANUAL_MERGE, mapOf("password" to "chosen"))
        val resolved = mapOf("item" to requireNotNull(manual.primary))
        assertEquals(resolved, b.sync(result.checkpoint, resolved, 4).items)
        assertFalse(conflict.toString().contains("password"))
    }

    @Test fun rollbackTamperingAndRevocation() = runBlocking {
        val base = a.sync(null, initial, 1)
        val head = "passvault_shared_head_v1"
        val old = requireNotNull(f.store.getManifest(head))
        val next = a.sync(base.checkpoint, emptyMap(), 2)
        val current = requireNotNull(f.store.getManifest(head))
        f.store.putManifest(head, old.bytes, current.etag)
        assertFails { b.sync(next.checkpoint, emptyMap(), 3) }
        f.store.putManifest(head, current.bytes, old.etag)
        val group = SyncMembership("vault", 2, ByteArray(32) { 11 }, setOf("alice"), setOf("bob"))
        val pin = a.rotate(group, requireNotNull(next.checkpoint))
        assertFails { b.sync(next.checkpoint, initial, 5) }
        assertFails { SyncEngine(group, f.identity("bob"), f.keys, f.store).sync(pin, initial, 5) }
        val newer = requireNotNull(f.store.getManifest(head))
        newer.bytes[0] = 0
        f.store.putManifest(head, newer.bytes, newer.etag)
        assertFails { SyncEngine(group, f.identity("alice"), f.keys, f.store).sync(pin, initial, 6) }
        Unit
    }

    @Test fun chunkRoundTripAndTampering() = runBlocking {
        val attachments = AttachmentChunks(f.crypto)
        val data = ByteArray(AttachmentChunks.SIZE + 37) { it.toByte() }
        val staged = mutableMapOf<String, ByteArray>()
        val plan = attachments.stage("vault", 1, data) { staged[it.sha256] = it.bytes }
        assertEquals(2, plan.chunks.size)
        attachments.upload(plan, f.store, staged::getValue)
        attachments.upload(plan, f.store) { error("Already uploaded") }
        assertContentEquals(data, attachments.download(plan) { requireNotNull(f.store.getObject(it)) })
        staged.getValue(plan.chunks.last())[25]++
        assertFails { attachments.download(plan, staged::getValue) }
        Unit
    }

    @Test fun objectBindsContext() = runBlocking {
        val ctx = ObjectContext("vault", "item", 1, SyncDeltaOperation.UPSERT_ITEM)
        val obj = f.keys.encrypt(f.group.epochRoot, ctx, "abc".encodeToByteArray())
        for (other in listOf(ObjectContext("other", "item", 1, ctx.type), ObjectContext("vault", "other", 1, ctx.type),
            ObjectContext("vault", "item", 2, ctx.type), ObjectContext("vault", "item", 1,
                SyncDeltaOperation.UPSERT_FOLDER))) {
            assertFails { f.keys.decrypt(f.group.epochRoot, other, obj) }
        }
        obj.bytes[0]++
        assertFails { f.keys.decrypt(f.group.epochRoot, ctx, obj) }
        Unit
    }

    @Test fun sharingRejectsReplayExpiryWrongKeyAndTampering() = runBlocking {
        val sharing = ItemSharing(f.crypto, f.identity("alice"), ::JcaAgreementKey)
        val recipient = JcaAgreementKey()
        val env = sharing.seal(initial.getValue("item"), setOf("name"), recipient.publicKey, 100)
        val receipts = mutableSetOf<String>()
        assertFails { sharing.open(env, recipient, 100, { true }, { true }) }
        assertFails { sharing.open(env, JcaAgreementKey(), 1, { true }, { true }) }
        assertFails { sharing.open(env, recipient, 1, { false }, { true }) }
        val tampered = EncryptedShareEnvelope(env.header, "AA" + env.ciphertext, env.signature, env.wrappedKey)
        assertFails { sharing.open(tampered, recipient, 1, { true }, { true }) }
        assertEquals(mapOf("name" to "a"), sharing.open(env, recipient, 1, { true }) { receipts.add(it.receipt) })
        assertFails { sharing.open(env, recipient, 2, { true }) { receipts.add(it.receipt) } }
        assertFalse(env.toString().contains(env.ciphertext))
    }

    @Test fun pairedLoopbackEngine() = runBlocking {
        val alice = LanPairingSession.create(f.crypto, f.identity("alice"), JcaAgreementKey(), "vault", 0)
        val bob = LanPairingSession.create(f.crypto, f.identity("bob"), JcaAgreementKey(), "vault", 0)
        val left = alice.match(bob.qr, 1)
        val right = bob.match(alice.qr, 1)
        assertEquals(left.sas, right.sas)
        assertEquals(6, left.sas.length)
        assertFails { alice.match(bob.qr, 2) }
        val leftKey = left.approve(right.sas, 2)
        val rightKey = right.approve(left.sas, 2)
        assertContentEquals(leftKey, rightKey)
        val loopback = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, loopback).use { server ->
            val serving = launch(Dispatchers.IO) {
                LanChannel(server.accept(), f.crypto, leftKey) { true }.use { channel ->
                    try {
                        while (true) LanSyncPeerTransport.serveOne(channel, f.store)
                    } catch (_: EOFException) {
                        // The client closed after its sync completed.
                    }
                }
            }
            val base = a.sync(null, initial, 1)
            LanChannel(Socket(loopback, server.localPort), f.crypto, rightKey) { true }.use { channel ->
                val peer = SyncEngine(f.group, f.identity("bob"), f.keys, LanSyncPeerTransport(channel))
                val pulled = peer.sync(null, emptyMap(), 2)
                assertEquals(initial, pulled.items)
                peer.sync(pulled.checkpoint, emptyMap(), 3)
            }
            serving.join()
            assertTrue(a.sync(base.checkpoint, initial, 4).items.isEmpty())
        }
    }
}
