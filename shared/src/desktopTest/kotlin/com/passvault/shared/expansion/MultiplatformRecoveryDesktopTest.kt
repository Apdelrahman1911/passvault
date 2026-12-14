@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package com.passvault.shared.expansion

import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.SodiumRuntime
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.SessionId
import com.passvault.core.domain.model.VaultMetadata
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.LockReason
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.security.VaultUiSecurityCoordinator
import com.passvault.shared.di.ExpansionSession
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okio.Buffer
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class MultiplatformRecoveryDesktopTest {
    @Test
    fun recoveryKitGeneratesVerifiesRevokesAndBumpsEpochWithRealCrypto() = runTest {
        SodiumRuntime.ensureInitialized()
        val tempDir = Files.createTempDirectory("passvault-mp-recovery-")
        try {
            val crypto = DesktopCryptoEngine()
            val vek = crypto.generateRandom(32).getOrThrow()
            val password = SensitiveText.from("Strong-Master-Pass!84")
            val context = testContext(tempDir.toString().toPath(), crypto, vek, password)
            val recovery = createMultiplatformExpansionRecovery(context)
            val kit = assertNotNull(recovery.recovery)

            // Without fresh master-password confirmation (cancelled prompt), generation must fail closed.
            assertFails { confirmWith(context, null) { kit.generate() } }

            // Provide fresh confirmation, generate, verify, reject tampered, then revoke.
            val code = confirmWith(context, "Strong-Master-Pass!84") { kit.generate() }
            val firstId = assertNotNull(kit.fingerprint())
            val invalid = SensitiveText.from("PV-RK1-AAAA-BBBB-CCCC")
            try {
                assertTrue(kit.verify(code))
                assertFalse(kit.verify(invalid))
                assertFails { confirmWith(context, "Wrong-Master-Pass!00") { kit.revoke() } }

                confirmWith(context, "Strong-Master-Pass!84") { kit.revoke() }
                assertNull(kit.fingerprint())
                assertFalse(kit.verify(code))

                // Regenerating produces a fresh slot with monotonic epoch.
                val secondCode = confirmWith(context, "Strong-Master-Pass!84") { kit.generate() }
                try {
                    val secondId = assertNotNull(kit.fingerprint())
                    assertNotEquals(firstId, secondId)
                    assertTrue(kit.verify(secondCode))
                    assertFalse(kit.verify(code))
                } finally {
                    secondCode.clear()
                }
            } finally {
                code.clear()
                invalid.clear()
                password.clear()
                vek.fill(0)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun emergencyAccessEnrollsRequestsReleasesAndSealsVekToRecipientX25519Key() = runTest {
        SodiumRuntime.ensureInitialized()
        val tempDir = Files.createTempDirectory("passvault-mp-emergency-")
        try {
            val crypto = DesktopCryptoEngine()
            val vek = crypto.generateRandom(32).getOrThrow()
            val password = SensitiveText.from("Strong-Emergency-Pass!92")
            var nowMillis = 1_700_000_000_000L
            val clock = object : Clock {
                override fun now(): Instant = Instant.fromEpochMilliseconds(nowMillis)
            }
            val context = testContext(tempDir.toString().toPath(), crypto, vek, password)
            val emergency = assertNotNull(createMultiplatformExpansionRecovery(context, clock).emergency)

            val recipient = SodiumAgreementKey()
            try {
                val pubBase64 = Base64.encode(recipient.publicKey)
                assertFails { confirmWith(context, null) { emergency.enroll(pubBase64, 7) } }

                confirmWith(context, "Strong-Emergency-Pass!92") { emergency.enroll(pubBase64, 7) }
                val enrolled = emergency.contacts().single()
                assertEquals(EmergencyStatus.Enrolled, enrolled.status)
                assertEquals(7, enrolled.waitingDays)

                confirmWith(context, "Strong-Emergency-Pass!92") { emergency.request(enrolled.id) }
                val requested = emergency.contacts().single()
                assertEquals(EmergencyStatus.Requested, requested.status)
                assertNotNull(requested.deadlineMillis)

                // Release without approveNow before waiting period elapses must fail.
                assertFails {
                    confirmWith(context, "Strong-Emergency-Pass!92") {
                        emergency.release(enrolled.id, approveNow = false)
                    }
                }

                // Advance clock past waiting period and release sealed VEK envelope.
                nowMillis += 7L * 86_400_000L + 1_000L
                val sealedBase64 = confirmWith(context, "Strong-Emergency-Pass!92") {
                    emergency.release(enrolled.id, approveNow = false)
                }
                assertEquals(EmergencyStatus.Released, emergency.contacts().single().status)
                verifyRecipientCanUnsealVek(crypto, recipient, enrolled.id, sealedBase64, vek)
            } finally {
                recipient.clear()
                password.clear()
                vek.fill(0)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private suspend fun verifyRecipientCanUnsealVek(
        crypto: DesktopCryptoEngine,
        recipient: SodiumAgreementKey,
        grantId: String,
        sealedBase64: String,
        expectedVek: ByteArray,
    ) {
        val buf = Buffer().write(Base64.decode(sealedBase64))
        assertEquals("PVE1", buf.readUtf8(4))
        assertEquals(grantId, buf.readUtf8(grantId.length.toLong()))
        val pubLen = buf.readInt()
        val ephemeralPub = buf.readByteArray(pubLen.toLong())
        val nonce = buf.readByteArray(24)
        val encodedEnvelope = buf.readByteArray()
        val normalized = CryptoEnvelope.normalize(encodedEnvelope)

        val shared = recipient.agree(ephemeralPub)
        val wrapKey = crypto.deriveSubkey(shared, "passvault/emergency-release/v1:$grantId").getOrThrow()
        val recoveredVek = crypto.decrypt(
            normalized,
            nonce,
            wrapKey,
            "PVE1:$grantId".encodeToByteArray(),
        ).getOrThrow()
        try {
            assertContentEquals(expectedVek, recoveredVek)
        } finally {
            shared.fill(0)
            wrapKey.fill(0)
            recoveredVek.fill(0)
            normalized.fill(0)
        }
    }

    private suspend fun <T> confirmWith(
        context: ExpansionContext,
        password: String?,
        action: suspend () -> T,
    ): T = coroutineScope {
        val responder = launch {
            val pending = context.authentication.pending.first { it != null }
            val submitted = password?.let(SensitiveText::from)
            if (pending == null || !pending.complete(submitted)) {
                submitted?.clear()
            }
        }
        try {
            action()
        } finally {
            responder.cancel()
        }
    }

    private fun testContext(
        dir: okio.Path,
        crypto: DesktopCryptoEngine,
        vek: ByteArray,
        expectedPassword: SensitiveText,
    ): ExpansionContext {
        val sessionId = SessionId("session-1")
        val state = MutableStateFlow<VaultSessionState>(VaultSessionState.Unlocked(sessionId))
        val vault = object : VaultRepository {
            override fun getSessionState(): StateFlow<VaultSessionState> = state
            override suspend fun exists() = Result.success(true)
            override suspend fun getMetadata(): Result<VaultMetadata> = error("unused")
            override suspend fun create(masterPassword: SensitiveText) = error("unused")
            override suspend fun unlock(masterPassword: SensitiveText) = Result.success(sessionId)
            override suspend fun lock(reason: LockReason) = Result.success(Unit)
            override suspend fun changeMasterPassword(currentPassword: SensitiveText, newPassword: SensitiveText) =
                Result.success(Unit)
        }
        val manager = object : VaultSessionManager {
            override suspend fun <T> withUnlockedSession(block: suspend (ByteArray) -> T): T = block(vek.copyOf())
            override suspend fun <T> lockAndRun(reason: LockReason, block: suspend () -> T): T = block()
            override suspend fun matchesMasterPassword(candidate: SensitiveText): Boolean =
                candidate.withExposed { chars ->
                    expectedPassword.withExposed { expected -> chars.contentEquals(expected) }
                }
        }
        return ExpansionContext(
            vaultId = "vault-11111111-2222-3333-4444-555555555555",
            directory = dir,
            crypto = crypto,
            coordinator = VaultUiSecurityCoordinator(),
            session = ExpansionSession(vault, sessionId),
            keys = manager,
        )
    }
}
