@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.shared.expansion

import com.passvault.core.crypto.LibsodiumCryptoEngine
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.security.recovery.EncryptedRecoveryState
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

class ExpansionPersistenceTest {
    @Test
    fun auditReopensFiltersRedactsAndClears() = runTest {
        withExpansionDirectory { directory ->
            val key = ByteArray(32) { 7 }
            val path = directory / "journal"
            try {
                fun open() = ExpansionAudit(testEncryptedState(path, key), FixedClock(42))
                open().record(ExpansionEvent.ApiRequest, AuditOutcome.Failed)
                open().record(ExpansionEvent.RecoveryVerified, AuditOutcome.Succeeded)
                val audit = open()
                val records = audit.snapshot()
                assertEquals(listOf(AuditCategory.Security, AuditCategory.Api), records.map { it.event.category })
                assertEquals(
                    "1970-01-01T00:00:00.042Z recovery.verified ok",
                    audit.summary(records.filter { it.event.category == AuditCategory.Security }),
                )
                assertFalse(FileSystem.SYSTEM.read(path) { readUtf8() }.contains("recovery.verified"))
                audit.clear()
                assertTrue(open().snapshot().isEmpty())
            } finally {
                key.fill(0)
            }
        }
    }

    @Test
    fun scheduleReopensRunsWhenDueAndRetainsOnlyCommittedOutputs() = runTest {
        withExpansionDirectory { directory ->
            val key = ByteArray(32) { 7 }
            val path = directory / "settings"
            val clock = FixedClock(100L)
            val versions = directory / "versions"
            var fail = false
            fun open() = ScheduledBackupController(testEncryptedState(path, key), { password, sink ->
                val bytes = password.toUtf8ByteArray()
                try {
                    assertEquals("test backup phrase", bytes.decodeToString())
                    val crypto = LibsodiumCryptoEngine()
                    val sealed = crypto.encrypt(bytes, key).getOrThrow()
                    try {
                        sink.write(sealed.ciphertext, sealed.ciphertext.size)
                        check(!fail)
                        sink.commit()
                    } finally {
                        sealed.clear()
                    }
                } finally {
                    bytes.fill(0)
                }
            }, { candidate ->
                candidate.withExposed { chars -> chars.concatToString() == "test master password" }
            }, versions, clock = clock)
            val password = SensitiveText.from("test backup phrase")
            val master = SensitiveText.from("test master password")
            try {
                assertNull(open().runIfDue())
                assertFails { open().configure(true, BackupCadence.Daily, 1, master) }
                assertFalse(open().current().enabled)
                open().configure(true, BackupCadence.Daily, 1, password)
                assertTrue(open().current().enabled)
                assertFalse(FileSystem.SYSTEM.read(path) { readUtf8() }.contains("test backup phrase"))
                assertEquals(AuditOutcome.Succeeded, open().runIfDue()?.lastOutcome)
                assertNull(open().runIfDue())
                val first = FileSystem.SYSTEM.list(versions).single()
                fail = true
                clock.millis++
                assertEquals(AuditOutcome.Failed, open().runNow().lastOutcome)
                assertEquals(first, FileSystem.SYSTEM.list(versions).single())
                fail = false
                assertEquals(AuditOutcome.Succeeded, open().runNow().lastOutcome)
                assertFalse(FileSystem.SYSTEM.exists(first))
                assertEquals(clock.millis, open().current().lastRun)
                open().configure(false, BackupCadence.Weekly, 3, null)
                assertNull(open().runIfDue())
                assertFails { open().configure(true, BackupCadence.Daily, 1, null) }
            } finally {
                password.clear()
                master.clear()
                key.fill(0)
            }
        }
    }

    @Test
    fun scheduledBackupFailurePreservesLastRunAndBacksOffBeforeRetrying() = runTest {
        withExpansionDirectory { directory ->
            val key = ByteArray(32) { 9 }
            val path = directory / "retry-settings"
            val clock = FixedClock(1_000L)
            val versions = directory / "retry-versions"
            var fail = false
            val controller = ScheduledBackupController(
                testEncryptedState(path, key),
                { _, sink ->
                    val payload = byteArrayOf(1, 2, 3, 4)
                    sink.write(payload, payload.size)
                    check(!fail)
                    sink.commit()
                },
                { false },
                versions,
                clock = clock,
            )
            val password = SensitiveText.from("retry backup passphrase")
            try {
                controller.configure(true, BackupCadence.Daily, 2, password)
                val first = controller.runIfDue()
                assertEquals(AuditOutcome.Succeeded, first?.lastOutcome)
                assertEquals(1_000L, first?.lastRun)

                // Next day: transient failure preserves lastRun (1_000L) and sets Failed outcome.
                clock.millis += 86_400_000L
                fail = true
                val failed = controller.runIfDue()
                assertEquals(AuditOutcome.Failed, failed?.lastOutcome)
                assertEquals(1_000L, failed?.lastRun)

                // Within the 15-minute backoff window, runIfDue() backs off without hammering.
                fail = false
                clock.millis += 5L * 60_000L
                assertNull(controller.runIfDue())

                // Once the 15-minute backoff elapses, runIfDue() retries and succeeds.
                clock.millis += 10L * 60_000L
                val recovered = controller.runIfDue()
                assertEquals(AuditOutcome.Succeeded, recovered?.lastOutcome)
                assertEquals(clock.millis, recovered?.lastRun)
            } finally {
                password.clear()
                key.fill(0)
            }
        }
    }

    @Test
    fun profileCountsSeparateUnknownCertificateExpiryFromOtherItems() {
        val production = ProfileCount().apply {
            include(CertificateState.Expired)
            include(CertificateState.Expired)
            include(CertificateState.Unknown)
            include(null)
        }.profile("production")
        val staging = ProfileCount().apply { include(CertificateState.Valid) }.profile("staging")
        assertEquals(4, production.itemCount)
        assertEquals(mapOf(CertificateState.Expired to 2, CertificateState.Unknown to 1), production.certificates)
        assertEquals(mapOf(CertificateState.Valid to 1), staging.certificates)
        assertFalse(production.toString().contains("production"))
    }

    @Test
    fun cadenceAndCertificateExpiryHaveInclusiveBoundaries() {
        val schedule = BackupSchedule(enabled = true, cadence = BackupCadence.Weekly, lastRun = 1L)
        assertFalse(schedule.due(604_800_000L))
        assertTrue(schedule.due(604_800_001L))
        assertEquals(CertificateState.Unknown, certificateState(null, 10L))
        assertEquals(CertificateState.Expired, certificateState(10L, 10L))
        assertEquals(CertificateState.ExpiringSoon, certificateState(2_592_000_010L, 10L))
        assertEquals(CertificateState.Valid, certificateState(2_592_000_011L, 10L))
    }
}

internal class FixedClock(var millis: Long) : Clock {
    override fun now(): Instant = Instant.fromEpochMilliseconds(millis)
}

internal fun testEncryptedState(path: Path, key: ByteArray) =
    EncryptedRecoveryState(LibsodiumCryptoEngine(), path, "vault", "test", { key.copyOf() })

internal suspend inline fun withExpansionDirectory(block: (Path) -> Unit) {
    val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "passvault-expansion-${Uuid.random()}"
    FileSystem.SYSTEM.createDirectory(directory, mustCreate = true)
    try {
        block(directory)
    } finally {
        FileSystem.SYSTEM.deleteRecursively(directory)
    }
}
