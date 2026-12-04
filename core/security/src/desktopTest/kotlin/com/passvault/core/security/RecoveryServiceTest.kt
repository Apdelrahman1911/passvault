package com.passvault.core.security

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.security.audit.SecurityAuditLog
import com.passvault.core.security.recovery.EmergencyAccessService
import com.passvault.core.security.recovery.EncryptedRecoveryState
import com.passvault.core.security.recovery.GrantState
import com.passvault.core.security.recovery.RecoveryKitGenerator
import com.passvault.core.security.recovery.RecoverySlot
import com.passvault.core.security.rotation.ReauthenticationGate
import com.passvault.core.security.rotation.SensitiveAction
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.util.UUID
import javax.crypto.KeyAgreement
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toOkioPath
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecoveryServiceTest {
    private val crypto = DesktopCryptoEngine()

    @Test
    fun persistedGrantRetainsItsWaitingPeriodAndDenial() = runTest {
        val directory = Files.createTempDirectory("passvault-emergency-state")
        val path = directory.resolve("grants").toOkioPath()
        val gate = ReauthenticationGate(VaultUiSecurityCoordinator(), { _, _ -> true })
        val recipient = KeyPairGenerator.getInstance("X25519").generateKeyPair().public
        var now = 1_000L
        fun reopen() = EmergencyAccessService.persistent(
            crypto, gate, SecurityAuditLog(),
            EncryptedRecoveryState(crypto, path, "vault", "grants", { ByteArray(32) { 7 } }),
        ) { now }
        try {
            val original = reopen()
            gate.authenticate(SensitiveAction.EMERGENCY_ENROLL, EmergencyAccessService.enrollmentTarget(recipient, 1))
            val id = original.enroll(recipient, 1)
            original.request(id)
            val restarted = reopen()
            assertEquals(GrantState.REQUESTED, restarted.state(id))
            assertEquals(86_401_000L, restarted.contacts().single().deadline)
            now += 86_399_999
            assertTrue(restarted.dueRequests().isEmpty())
            now++
            assertEquals(listOf(id), restarted.dueRequests())
            restarted.deny(id)
            assertEquals(GrantState.DENIED, reopen().state(id))
        } finally {
            gate.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun activeRecoveryGenerationSurvivesRestartAndRejectsOldSlots() = runTest {
        val directory = Files.createTempDirectory("passvault-recovery-state")
        val path = directory.resolve("kit").toOkioPath()
        val slot = RecoverySlot(UUID.randomUUID(), 1, UUID.randomUUID())
        val gate = ReauthenticationGate(VaultUiSecurityCoordinator(), { _, _ -> true })
        val vek = ByteArray(32) { 27 }
        fun reopen() = RecoveryKitGenerator(
            crypto, EncryptedRecoveryState(crypto, path, slot.vault.toString(), "kit", { ByteArray(32) { 8 } }),
        )
        try {
            reopen().generate(slot, vek).use { original ->
                gate.authenticate(SensitiveAction.RECOVERY_EXPORT, slot.binding())
                val html = java.io.StringWriter()
                original.printableSheet(gate).renderHtml(html)
                val printed = html.toString().substringAfter("<pre>").substringBefore("</pre>").toCharArray()
                try {
                    assertEquals(slot, reopen().activeSlot())
                    val recovered = reopen().recoverActive(printed)
                    assertContentEquals(vek, recovered)
                    recovered.fill(0)
                    val next = slot.copy(epoch = 2, id = UUID.randomUUID())
                    reopen().generate(next, vek).close()
                    assertEquals(next, reopen().activeSlot())
                    assertFails { reopen().recoverActive(printed) }
                    assertFails { reopen().recover(slot, printed, original.envelope) }
                    reopen().revokeActive()
                    assertNull(reopen().activeSlot())
                    assertEquals(3L, reopen().nextEpoch())
                    assertFails { reopen().recoverActive(printed) }
                    assertFails { reopen().generate(next, vek) }
                } finally {
                    printed.fill('\u0000')
                }
            }
        } finally {
            vek.fill(0)
            gate.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun kitChecksChecksumAndVaultBinding() = runTest {
        val generator = RecoveryKitGenerator(crypto)
        val slot = RecoverySlot(UUID.randomUUID(), 1, UUID.randomUUID())
        val gate = ReauthenticationGate(VaultUiSecurityCoordinator(), { _, _ -> true })
        val vek = ByteArray(32) { it.toByte() }
        generator.generate(slot, vek).use { kit ->
            assertTrue("REDACTED" in kit.toString())
            assertFails { kit.printableSheet(gate) }
            gate.authenticate(SensitiveAction.RECOVERY_EXPORT, slot.binding())
            val sheet = kit.printableSheet(gate)
            assertTrue("REDACTED" in sheet.toString())
            val html = java.io.StringWriter()
            sheet.renderHtml(html)
            assertFails { sheet.renderHtml(html) }
            val key = html.toString().substringAfter("<pre>").substringBefore("</pre>").toCharArray()
            assertContentEquals(vek, generator.recover(slot, key, kit.envelope))
            assertFails { generator.recover(slot.copy(epoch = 2), key, kit.envelope) }
            key[key.lastIndex] = if (key.last() == 'A') 'B' else 'A'
            assertFails { generator.recover(slot, key, kit.envelope) }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun automaticReleaseWaitsWithoutRetainingVaultKey() = runTest {
        val key = KeyPairGenerator.getInstance("X25519").generateKeyPair().public
        val gate = ReauthenticationGate(VaultUiSecurityCoordinator(), { _, _ -> true })
        val service = EmergencyAccessService(crypto, gate, SecurityAuditLog()) { testScheduler.currentTime }
        gate.authenticate(SensitiveAction.EMERGENCY_ENROLL, EmergencyAccessService.enrollmentTarget(key, 2))
        val id = service.enroll(key, 2)
        service.request(id)
        val loan = ByteArray(32) { 1 }
        service.awaitAutomaticRelease(id) {
            assertEquals(2 * 86_400_000L, testScheduler.currentTime)
            loan
        }
        assertTrue(loan.all { it == 0.toByte() })
        assertEquals(GrantState.RELEASED, service.state(id))
    }

    @Test
    fun revocationRequiresFreshAuthenticationAndPreventsRelease() = runTest {
        val recipient = KeyPairGenerator.getInstance("X25519").generateKeyPair().public
        val gate = ReauthenticationGate(VaultUiSecurityCoordinator(), { _, _ -> true })
        val audit = SecurityAuditLog()
        var now = 0L
        val service = EmergencyAccessService(crypto, gate, audit) { now }
        gate.authenticate(SensitiveAction.EMERGENCY_ENROLL, EmergencyAccessService.enrollmentTarget(recipient, 1))
        val id = service.enroll(recipient, 1)
        service.request(id)
        assertFails { service.revoke(id) }
        gate.authenticate(SensitiveAction.EMERGENCY_REVOKE, id.toString())
        service.revoke(id)
        now = 86_400_000L
        assertEquals(GrantState.REVOKED, service.state(id))
        assertTrue(service.dueRequests().isEmpty())
        assertFails { service.release(id, ByteArray(32)) }
        assertFails { service.request(id) }
        assertEquals(com.passvault.core.security.audit.SecurityEvent.REVOKE, audit.snapshot().last().event)
    }

    @Test
    fun emergencyDecisionsAndRecipientDecryption() = runTest {
        val recipient = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        var now = 0L
        val gate = ReauthenticationGate(VaultUiSecurityCoordinator(), { _, _ -> true })
        val service = EmergencyAccessService(crypto, gate, SecurityAuditLog()) { now }
        val vek = ByteArray(32) { it.toByte() }
        suspend fun enroll(): UUID {
            val target = EmergencyAccessService.enrollmentTarget(recipient.public, 1)
            gate.authenticate(SensitiveAction.EMERGENCY_ENROLL, target)
            return service.enroll(recipient.public, 1)
        }
        assertFails { service.enroll(recipient.public, 1) }
        val denied = enroll()
        service.request(denied)
        service.deny(denied)
        assertFails { service.release(denied, vek) }
        for (early in listOf(true, false)) {
            val id = enroll()
            service.request(id)
            assertFails { service.release(id, vek, early) }
            if (early) {
                gate.authenticate(SensitiveAction.EMERGENCY_APPROVE, id.toString())
            } else {
                now += 86_400_000
                assertEquals(listOf(id), service.dueRequests())
            }
            val envelope = service.release(id, vek, early)
            val secret = KeyAgreement.getInstance("X25519").run {
                init(recipient.private)
                doPhase(envelope.ephemeralKey, true)
                generateSecret()
            }
            val context = "PV-EMERGENCY-1:$id"
            val kek = crypto.deriveSubkey(secret, context).getOrThrow()
            val wrapped = envelope.wrapped
            assertContentEquals(vek, crypto.decrypt(wrapped.ciphertext, wrapped.nonce, kek,
                context.encodeToByteArray()).getOrThrow())
            assertEquals(GrantState.RELEASED, service.state(id))
            assertFails { service.release(id, vek, early) }
        }
    }
}
