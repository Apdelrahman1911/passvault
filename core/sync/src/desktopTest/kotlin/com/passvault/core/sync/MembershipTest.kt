package com.passvault.core.sync

import com.passvault.core.sync.crypto.JcaAgreementKey
import com.passvault.core.sync.model.DeviceRegistry
import com.passvault.core.sync.model.EnrolledDevice
import com.passvault.core.sync.model.SignedMembership
import com.passvault.core.sync.sharing.ItemSharing
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.toByteString

class MembershipTest {
    private val f = Fixture()

    @Test fun signedEpochGrantsExcludeRemovedDevice() = runBlocking {
        val authority = f.identity("alice")
        val registry = DeviceRegistry(f.crypto, authority, ItemSharing(f.crypto, authority, ::JcaAgreementKey), "alice")
        val firstKey = JcaAgreementKey()
        val secondKey = JcaAgreementKey()
        fun device(id: String, key: JcaAgreementKey) = EnrolledDevice(id, assertNotNull(authority.fingerprint(id)),
            key.publicKey.toByteString().base64())
        val first = registry.enroll("vault", null, device("alice", firstKey))
        val second = registry.enroll("vault", first.signed, device("bob", secondKey))
        val alice = registry.accept(second, first.signed, "alice", firstKey, 1)
        val bob = registry.accept(second, first.signed, "bob", secondKey, 1)
        assertContentEquals(alice.epochRoot, bob.epochRoot)
        val final = registry.revoke(second.signed, "bob")
        val rotated = registry.accept(final, second.signed, "alice", firstKey, 2)
        assertEquals(setOf("bob"), rotated.revoked)
        assertFalse(bob.epochRoot.contentEquals(rotated.epochRoot))
        assertFails { registry.accept(final, second.signed, "bob", secondKey, 2) }
        assertFails { registry.verify(second.signed, final.signed) }
        val fake = SignedMembership(final.signed.revision, first.signed.signature)
        assertFails { registry.verify(fake, second.signed) }
        val unsignedPrevious = SignedMembership(second.signed.revision, first.signed.signature)
        assertFails { registry.revoke(unsignedPrevious, "bob") }
        Unit
    }

    @Test fun compactionRequiresEveryDeviceAndRetainsOfflineDeletion() = runBlocking {
        val alice = f.engine("alice")
        val bob = f.engine("bob")
        val item = mapOf("item" to mapOf("value" to "original"))
        val created = alice.sync(null, item, 0)
        val deleted = assertNotNull(alice.sync(created.checkpoint, emptyMap(), 100).checkpoint)
        val approvals = mapOf("alice" to alice.acknowledge(deleted), "bob" to bob.acknowledge(deleted))
        assertFails { alice.compact(deleted, approvals - "bob", 120, 20) }
        assertEquals(deleted.revision, alice.compact(deleted, approvals, 119, 20).revision)
        val compacted = alice.compact(deleted, approvals, 120, 20)
        assertEquals(deleted.revision + 1, compacted.revision)
        assertFails { bob.sync(created.checkpoint, item, 130) }
        assertFails { bob.sync(null, item, 130) }
        assertEquals(emptyMap(), bob.sync(null, emptyMap(), 130).items)
    }
}
