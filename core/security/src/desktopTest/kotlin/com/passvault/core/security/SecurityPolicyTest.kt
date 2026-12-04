package com.passvault.core.security

import com.passvault.core.security.audit.SecurityAuditLog
import com.passvault.core.security.audit.SecurityEvent
import com.passvault.core.security.breach.BreachCheckConsent
import com.passvault.core.security.breach.BreachFinding
import com.passvault.core.security.breach.BreachMonitorService
import com.passvault.core.security.breach.OfflineBreachIndex
import com.passvault.core.security.kdf.Argon2idBenchmarkService
import com.passvault.core.security.kdf.Argon2idProfile
import com.passvault.core.security.kdf.KdfDowngradeGuard
import com.passvault.core.security.kdf.KdfSettings
import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.security.rotation.ReauthenticationGate
import com.passvault.core.security.rotation.SensitiveAction
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SecurityPolicyTest {
    @Test
    fun breachConsentAndExactSuffix() = runTest {
        val calls = mutableListOf<String>()
        val hash = "5BAA61E4C9B93F3F0682250B6CF8331B7EE68FD8"
        var count = 42
        val monitor = BreachMonitorService { prefix ->
            calls.add(prefix)
            "${hash.drop(5)}:$count"
        }
        val bytes = "password".encodeToByteArray()
        assertEquals(BreachFinding.NOT_CHECKED, monitor.check(bytes))
        assertEquals(BreachFinding.PRESENT, monitor.check(bytes, offline = OfflineBreachIndex(sequenceOf("$hash:3"))))
        assertTrue(calls.isEmpty())
        assertEquals(BreachFinding.PRESENT, monitor.check(bytes, BreachCheckConsent.OPTED_IN))
        count = 0
        assertEquals(BreachFinding.NO_MATCH, monitor.check(bytes, BreachCheckConsent.OPTED_IN))
        assertEquals(listOf("5BAA6", "5BAA6"), calls)
        for (invalid in listOf("", "A".repeat(256 * 1024 + 1))) {
            assertFails { BreachMonitorService { invalid }.check(bytes, BreachCheckConsent.OPTED_IN) }
        }
    }

    @Test
    fun offlineReaderRejectsOversizedRecordsBeforeReadingTheRemainder() {
        val reader = java.io.StringReader("A".repeat(1024))
        assertFails { OfflineBreachIndex.read(reader::read) {} }
        assertEquals('A'.code, reader.read())
    }

    @Test
    fun retainedAuditWindowRestoresAndContinuesItsChain() {
        val log = SecurityAuditLog()
        repeat(SecurityAuditLog.RETENTION + 2) { log.append(SecurityEvent.LOCK, it.toLong()) }
        val entries = log.snapshot()
        assertEquals(SecurityAuditLog.RETENTION, entries.size)
        assertEquals(2L, entries.first().timeMillis)
        val restored = SecurityAuditLog.restore(entries, log.checkpoint())
        assertFalse(SecurityAuditLog.verifyChainIntegrity(entries.drop(1), log.checkpoint()))
        log.append(SecurityEvent.UNLOCK, 5000)
        restored.append(SecurityEvent.UNLOCK, 5000)
        assertEquals(log.checkpoint(), restored.checkpoint())
    }

    @Test
    fun checkpointDetectsMutationDeletionReorderingAndTruncation() {
        val log = SecurityAuditLog()
        SecurityEvent.entries.forEachIndexed { index, event -> log.append(event, index.toLong()) }
        val entries = log.snapshot()
        val checkpoint = log.checkpoint()
        assertTrue(SecurityAuditLog.verifyChainIntegrity(entries, checkpoint))
        for (changed in listOf(entries + entries.last(), entries.dropLast(1), entries - entries[2], entries.reversed(),
            listOf(entries.first().copy(timeMillis = 99)) + entries.drop(1))) {
            assertFalse(SecurityAuditLog.verifyChainIntegrity(changed, checkpoint))
        }
    }

    @Test
    fun kdfFloorAndIndependentCostReductions() {
        assertFails { KdfSettings(65_535, 3) }
        assertFails { KdfSettings(65_536, 2) }
        assertFails { KdfSettings(65_536, 3, 0) }
        val old = KdfSettings(131_072, 3)
        val new = KdfSettings(65_536, 5)
        assertFails { KdfDowngradeGuard.validate(old, new, confirmed = true) }
        KdfDowngradeGuard.validate(old, new, confirmed = true, reauthenticated = true)
        val bench = Argon2idBenchmarkService(DesktopCryptoEngine())
        assertEquals(Argon2idProfile.MODERATE, bench.recommend(mapOf(
            Argon2idProfile.INTERACTIVE to 200L, Argon2idProfile.MODERATE to 400L, Argon2idProfile.HIGH to 900L,
        )))
    }

    @Test
    fun benchmarkMeasuresRealArgon2id() = runTest {
        val benchmark = Argon2idBenchmarkService(DesktopCryptoEngine())
        val measured = benchmark.benchmark()
        assertTrue(measured.getValue(Argon2idProfile.INTERACTIVE) > 0)
        assertTrue(benchmark.recommend(measured) in measured.keys)
    }

    @Test
    fun lockDuringChallengeInvalidatesLateSuccess() = runTest {
        val coordinator = VaultUiSecurityCoordinator()
        val gate = ReauthenticationGate(coordinator, { _, _ ->
            coordinator.clearEntrySensitiveStateForLock()
            true
        })
        assertFalse(gate.authenticate(SensitiveAction.PLAINTEXT_EXPORT, "scope"))
        assertFails { gate.consume(SensitiveAction.PLAINTEXT_EXPORT, "scope") }
    }

    @Test
    fun scopedOneUseLeaseClearsOnLockAndExpiry() = runTest {
        var now = 1L
        val gate = ReauthenticationGate(VaultUiSecurityCoordinator(), { _, _ -> true }) { now }
        val action = SensitiveAction.ROTATE
        gate.authenticate(action, "vault")
        gate.consume(action, "vault")
        assertFails { gate.consume(action, "vault") }
        gate.authenticate(action, "vault")
        assertFails { gate.consume(action, "another vault") }
        assertFails { gate.consume(action, "vault") }
        gate.authenticate(action, "vault")
        now += 60_000
        assertFails { gate.consume(action, "vault") }
        gate.authenticate(action, "vault")
        gate.onLock()
        assertFails { gate.consume(action, "vault") }
    }
}
