package com.passvault.core.sync

import com.passvault.core.sync.crypto.AttachmentChunkCache
import com.passvault.core.sync.crypto.AttachmentChunks
import com.passvault.core.sync.crypto.AttachmentPlan
import com.passvault.core.sync.crypto.JcaAgreementKey
import com.passvault.core.sync.crypto.SyncWire
import com.passvault.core.sync.model.ConflictDecision
import com.passvault.core.sync.model.ResolutionPolicy
import com.passvault.core.sync.model.resolve
import com.passvault.core.sync.p2p.LanPairingSession
import com.passvault.core.sync.sharing.AgreementKey
import com.passvault.core.sync.transport.SyncTransport
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlinx.coroutines.test.runTest

class SyncSafetyTest {
    private val f = Fixture()

    @Test fun conflictPoliciesPublishWithoutDiscardingConcurrentEdit() = runTest {
        for (policy in ResolutionPolicy.entries) {
            val vault = Fixture()
            val engine = vault.engine("alice")
            val item = mapOf("record" to mapOf("title" to "base"))
            val original = engine.sync(null, item, 1)
            val remote = mapOf("record" to mapOf("title" to "remote"))
            engine.sync(original.checkpoint, remote, 2)
            val local = mapOf("record" to mapOf("title" to "local"))
            val conflict = engine.sync(original.checkpoint, local, 3)
            val manual = mapOf("title" to "manual")
            val resolution = conflict.resolve(mapOf("record" to ConflictDecision(policy, manual, "copy")))
            val published = resolution.publish(engine, 4)
            val expected = when (policy) {
                ResolutionPolicy.KEEP_LOCAL -> local
                ResolutionPolicy.KEEP_REMOTE -> remote
                ResolutionPolicy.KEEP_BOTH_COPY -> remote + ("copy" to local.getValue("record"))
                ResolutionPolicy.MANUAL_MERGE -> mapOf("record" to manual)
            }
            assertEquals(expected, published.items)
        }
    }

    @Test fun staleCasMergesConcurrentDeviceBeforeRetry() = runTest {
        val a = f.engine("alice")
        val initial = a.sync(null, emptyMap(), 1)
        var race = true
        val racing = object : SyncTransport by f.store {
            override suspend fun putManifest(deviceId: String, bytes: ByteArray, ifMatchEtag: String?): String? {
                if (race) {
                    race = false
                    a.sync(initial.checkpoint, mapOf("first" to mapOf("key" to "left")), 2)
                }
                return f.store.putManifest(deviceId, bytes, ifMatchEtag)
            }
        }
        val engine = SyncEngine(f.group, f.identity("bob"), f.keys, racing)
        val result = engine.sync(initial.checkpoint, mapOf("second" to mapOf("key" to "right")), 3)
        assertEquals(setOf("first", "second"), result.items.keys)
    }

    @Test fun oversizedAttachmentIsRejectedBeforeFetchingChunks() = runTest {
        val input = byteArrayOf(1, 2)
        val plan = AttachmentChunks(f.crypto).stage("vault", 1, input) {}
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            AttachmentChunks(f.crypto, maxTotalBytes = 1).download(plan) { error("Unexpected fetch") }
        }
        Unit
    }

    @Test fun resumedDownloadReusesOnlyVerifiedChunks() = runTest {
        val chunks = AttachmentChunks(f.crypto)
        val input = ByteArray(AttachmentChunks.SIZE + 1) { 7 }
        val staged = mutableMapOf<String, ByteArray>()
        val plan = chunks.stage("vault", 1, input) { staged[it.sha256] = it.bytes }
        chunks.upload(plan, f.store, staged::getValue)
        val fetched = mutableMapOf<String, ByteArray>()
        val cache = object : AttachmentChunkCache {
            override suspend fun get(hash: String) = fetched[hash]
            override suspend fun put(hash: String, bytes: ByteArray) { fetched[hash] = bytes }
        }
        val interrupt = object : SyncTransport by f.store {
            override suspend fun getObject(id: String): ByteArray? {
                check(id != plan.chunks.last())
                return f.store.getObject(id)
            }
        }
        assertFails { chunks.download(plan, interrupt, cache) }
        assertEquals(setOf(plan.chunks.first()), fetched.keys)
        f.store.deleteObject(plan.chunks.first())
        val restored = AttachmentPlan.decodeFromEncryptedRecord(plan.encodeForEncryptedRecord())
        assertContentEquals(input, chunks.download(restored, f.store, cache))
    }

    @Test fun wrapKeysBoundToVaultAndEpoch() = runTest {
        val vek = f.crypto.generateMasterKey().getOrThrow()
        val wrapped = f.keys.wrapEpochRoot(vek, "vault", 2, f.group.epochRoot)
        assertContentEquals(f.group.epochRoot, f.keys.unwrapEpochRoot(vek, "vault", 2, wrapped))
        assertFails { f.keys.unwrapEpochRoot(vek, "vault", 1, wrapped) }
        assertFails { f.keys.unwrapEpochRoot(vek, "other", 2, wrapped) }
        assertEquals("[REDACTED]", wrapped.toString())
    }

    @Test fun pairingRejectsInvalidAgreementOutput() = runTest {
        val peer = LanPairingSession.create(f.crypto, f.identity("bob"), JcaAgreementKey(), "vault", 0)
        for (invalid in listOf(ByteArray(32), ByteArray(31) { 1 })) {
            val key = object : AgreementKey {
                override val publicKey = JcaAgreementKey().publicKey
                override fun agree(peerPublic: ByteArray) = invalid.copyOf()
            }
            val session = LanPairingSession.create(f.crypto, f.identity("alice"), key, "vault", 0)
            assertFails { session.match(peer.qr, 1) }
        }
    }

    @Test fun invitationExpiresAndMismatchConsumesApproval() = runTest {
        suspend fun create(id: String) = LanPairingSession.create(f.crypto, f.identity(id), JcaAgreementKey(),
            "vault", 0)
        val left = create("alice")
        val right = create("bob")
        assertFails { left.match(right.qr, 120_000) }
        val pending = left.match(right.qr, 1)
        assertFails { pending.approve("incorrect", 2) }
        assertFails { pending.approve(pending.sas, 3) }
        val other = right.match(left.qr, 1)
        assertFails { other.approve(other.sas, 120_000) }
        Unit
    }

    @Test fun canonicalManifestWireRejectsAmbiguousEncoding() {
        val left = mapOf("aa" to 2, "z" to 1)
        val right = mapOf("z" to 1, "aa" to 2)
        assertContentEquals(SyncWire.encode(left), SyncWire.encode(right))
        assertEquals(left, SyncWire.decode(SyncWire.encode(right)))
        assertFails { SyncWire.decode<Int>(byteArrayOf(24, 1)) }
        assertFails { SyncWire.decode<Int>(byteArrayOf(0, 0)) }
    }

    @Test fun localSyncRetryDoesNotDeleteUncommittedRemoteItemOnConcurrentLocalEdit() = runTest {
        val alice = f.engine("alice")
        val bob = f.engine("bob")
        val initial = alice.sync(null, mapOf("a" to mapOf("title" to "A")), 1)
        val bobInit = bob.sync(null, mapOf("a" to mapOf("title" to "A")), 2)
        alice.sync(initial.checkpoint, mapOf("a" to mapOf("title" to "A"), "r" to mapOf("title" to "Remote")), 3)

        var generation = 1L
        var storedCheckpoint = bobInit.checkpoint
        var storedItems: Map<String, Map<String, String>> = mapOf("a" to mapOf("title" to "A"))
        var failFirstCommit = true
        val localStore = object : LocalVaultSyncStore {
            override suspend fun snapshot(): LocalSyncSnapshot =
                LocalSyncSnapshot(generation, storedCheckpoint, storedItems)

            override suspend fun commit(
                generation: Long,
                checkpoint: SyncCheckpoint,
                items: Map<String, Map<String, String>>,
            ): Boolean {
                if (failFirstCommit) {
                    failFirstCommit = false
                    this@runTest.let {
                        storedItems = storedItems + ("l" to mapOf("title" to "Local"))
                    }
                    return false
                }
                storedCheckpoint = checkpoint
                storedItems = items
                return true
            }
        }

        val result = LocalSyncSession(bob, localStore).sync(now = 4)
        assertEquals(setOf("a", "r", "l"), result.items.keys)
        assertEquals(setOf("a", "r", "l"), storedItems.keys)
    }
}
