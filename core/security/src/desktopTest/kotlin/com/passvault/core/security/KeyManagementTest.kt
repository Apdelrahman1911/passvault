package com.passvault.core.security

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.security.audit.SecurityEvent
import com.passvault.core.security.hardware.Fido2HmacSecretAdapter
import com.passvault.core.security.hardware.HardwareCapability
import com.passvault.core.security.hardware.HardwareKeyCredential
import com.passvault.core.security.hardware.HardwareKeyPolicy
import com.passvault.core.security.rotation.EncryptedRotationStore
import com.passvault.core.security.rotation.GenerationStorage
import com.passvault.core.security.rotation.ReauthenticationGate
import com.passvault.core.security.rotation.RotationGeneration
import com.passvault.core.security.rotation.RotationRecord
import com.passvault.core.security.rotation.SensitiveAction
import com.passvault.core.security.rotation.VekRotationCoordinator
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeyManagementTest {
    private val crypto = DesktopCryptoEngine()

    @Test
    fun rotationPublishesOnlyAfterInventoryVerification() = runTest {
        val old = ByteArray(32)
        val recordKey = crypto.deriveSubkey(old, "record:1").getOrThrow()
        val aad = "test".encodeToByteArray()
        val plaintext = "record contents".encodeToByteArray()
        var live = RotationRecord("record:1", aad, crypto.encrypt(plaintext, recordKey, aad).getOrThrow())
        var epoch = 1
        var reject = true
        var retainedKey = old
        val storage = GenerationStorage { block ->
            var staged = live
            var stagedKey = retainedKey
            var stagedEpoch = epoch
            block(object : RotationGeneration {
                override val activeVek = retainedKey
                override suspend fun visitRecords(visitor: suspend (RotationRecord) -> Unit) = visitor(live)
                override suspend fun stageVerifiedRecord(record: RotationRecord) {
                    staged = record
                }
                override suspend fun wrapRetainedSlotsAndVerify(newVek: ByteArray) {
                    stagedKey = newVek.copyOf()
                }
                override suspend fun verifyCompleteInventory() = check(!reject)
                override suspend fun advanceEpochAndAudit(event: SecurityEvent) {
                    assertEquals(SecurityEvent.VEK_ROTATED, event)
                    stagedEpoch++
                }
            })
            live = staged
            retainedKey = stagedKey
            epoch = stagedEpoch
        }
        val gate = ReauthenticationGate(VaultUiSecurityCoordinator(), { _, _ -> true })
        val coordinator = VekRotationCoordinator(crypto, gate, EncryptedRotationStore(crypto, storage))
        gate.authenticate(SensitiveAction.ROTATE, "v")
        assertFails { coordinator.rotate("v") }
        assertEquals(1, epoch)
        assertContentEquals(old, retainedKey)
        reject = false
        gate.authenticate(SensitiveAction.ROTATE, "v")
        coordinator.rotate("v")
        assertEquals(2, epoch)
        assertFalse(retainedKey.contentEquals(old))
        val fresh = crypto.deriveSubkey(retainedKey, live.keyContext).getOrThrow()
        assertContentEquals(plaintext, crypto.decrypt(live.encrypted.ciphertext,
            live.encrypted.nonce, fresh, aad).getOrThrow())
    }

    @Test
    fun hardwareEnrollmentRequiresStablePrfAndRemainsRevocable() = runTest {
        val challenges = mutableSetOf<String>()
        val adapter = object : Fido2HmacSecretAdapter {
            override fun capability() = HardwareCapability.READY
            override suspend fun verifiedPrf(credential: HardwareKeyCredential, challenge: ByteArray): ByteArray {
                assertTrue("REDACTED" in credential.toString())
                assertTrue(challenges.add(challenge.toHexString()))
                return ByteArray(32) { 7 }
            }
        }
        val gate = ReauthenticationGate(VaultUiSecurityCoordinator(), { _, _ -> true })
        val policy = HardwareKeyPolicy(adapter, crypto) { gate.consume(SensitiveAction.HARDWARE_CHANGE, it) }
        assertFails { policy.enroll("key", "passvault.example") }
        gate.authenticate(
            SensitiveAction.HARDWARE_CHANGE,
            HardwareKeyPolicy.enrollmentTarget("key", "passvault.example"),
        )
        policy.enroll("key", "passvault.example")
        val first = policy.deriveUnlockKey("key", ByteArray(32))
        assertFalse(first.contentEquals(policy.deriveUnlockKey("key", ByteArray(32) { 1 })))
        gate.authenticate(SensitiveAction.HARDWARE_CHANGE, HardwareKeyPolicy.revocationTarget("key"))
        assertFails { policy.revoke("key") }
        gate.authenticate(
            SensitiveAction.HARDWARE_CHANGE,
            HardwareKeyPolicy.enrollmentTarget("backup", "passvault.example"),
        )
        policy.enroll("backup", "passvault.example")
        gate.authenticate(SensitiveAction.HARDWARE_CHANGE, HardwareKeyPolicy.revocationTarget("key"))
        policy.revoke("key")
        assertEquals(setOf("backup"), policy.enrolledIds())
        assertFails { policy.deriveUnlockKey("key", ByteArray(32)) }
    }
}
