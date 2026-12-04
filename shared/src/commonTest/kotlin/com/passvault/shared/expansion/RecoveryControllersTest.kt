package com.passvault.shared.expansion

import com.passvault.core.domain.model.SensitiveText
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class RecoveryControllersTest {
    @Test
    fun verifyWipesBorrowedCharactersAfterSuccessAndFailure() = runTest {
        var exposed: CharArray? = null
        var active = false
        val controller = RecoveryKitController(object : RecoveryKitAccess {
            override suspend fun activeFingerprint() = "fingerprint".takeIf { active }
            override suspend fun generate(): SensitiveText {
                check(!active)
                active = true
                return SensitiveText.from("example")
            }
            override suspend fun verify(code: CharArray): Boolean {
                exposed = code
                check(active)
                return code.concatToString() == "example"
            }
            override suspend fun revoke() {
                active = false
            }
        })
        assertNull(controller.fingerprint())
        val code = controller.generate()
        val invalid = SensitiveText.from("different")
        try {
            assertNotNull(controller.fingerprint())
            assertTrue(controller.verify(code))
            assertTrue(requireNotNull(exposed).all { it == '\u0000' })
            assertFalse(controller.verify(invalid))
            assertTrue(requireNotNull(exposed).all { it == '\u0000' })
            controller.revoke()
            assertFails { controller.verify(code) }
            assertTrue(requireNotNull(exposed).all { it == '\u0000' })
        } finally {
            code.clear()
            invalid.clear()
        }
    }

    @Test
    fun emergencyValidatesEnrollmentAndProjectsCountdown() = runTest {
        val contact = EmergencyContact("id", "public fingerprint", 7, EmergencyStatus.Requested, 20L)
        var enrolled: Pair<String, Int>? = null
        val controller = EmergencyAccessController(object : EmergencyAccess {
            override suspend fun contacts() = listOf(contact)
            override suspend fun enroll(publicKey: String, waitingDays: Int) {
                enrolled = publicKey to waitingDays
            }
            override suspend fun request(id: String) = Unit
            override suspend fun release(id: String, approveNow: Boolean) = "sealed"
            override suspend fun deny(id: String) = Unit
            override suspend fun cancel(id: String) = Unit
            override suspend fun revoke(id: String) = Unit
        })
        assertFails { controller.enroll("key", 0) }
        assertFails { controller.enroll("key", 31) }
        assertFails { controller.enroll("", 7) }
        assertNull(enrolled)
        controller.enroll("public key", 7)
        assertEquals("public key" to 7, enrolled)
        val pending = controller.contacts().single()
        assertEquals(10.milliseconds, pending.remaining(10L))
        assertEquals(Duration.ZERO, pending.remaining(21L))
        assertNull(pending.copy(status = EmergencyStatus.Released).remaining(21L))
    }
}
