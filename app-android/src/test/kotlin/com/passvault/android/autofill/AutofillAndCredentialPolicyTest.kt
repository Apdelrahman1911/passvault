package com.passvault.android.autofill

import com.passvault.android.credentials.preserveClientDataHash
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AutofillAndCredentialPolicyTest {
    @Test
    fun rejectsMissingOrMismatchedNewPasswordAndConfirmation() {
        val roles = setOf(FieldRole.CURRENT_PASSWORD, FieldRole.NEW_PASSWORD, FieldRole.CONFIRM_PASSWORD)
        val old = mapOf(FieldRole.CURRENT_PASSWORD to "old".toCharArray())
        assertFailsWith<IllegalArgumentException> { submittedPassword(roles, old) }
        val changed = old + (FieldRole.NEW_PASSWORD to "new".toCharArray())
        assertFailsWith<IllegalArgumentException> { submittedPassword(roles, changed) }
        assertFailsWith<IllegalArgumentException> {
            submittedPassword(roles, changed + (FieldRole.CONFIRM_PASSWORD to "old".toCharArray()))
        }
        val confirmed = changed + (FieldRole.CONFIRM_PASSWORD to "new".toCharArray())
        assertContentEquals("new".toCharArray(), submittedPassword(roles, confirmed))
    }

    @Test
    fun preservesExactOsHashAndRejectsOtherLengths() {
        val hash = ByteArray(32) { (it * 7).toByte() }
        val copy = preserveClientDataHash(hash)
        assertContentEquals(hash, copy)
        hash.fill(0)
        assertEquals(7, copy[1].toInt())
        for (size in listOf(0, 31, 33)) {
            assertFailsWith<IllegalArgumentException> { preserveClientDataHash(ByteArray(size)) }
        }
    }

    @Test
    fun requestIsRedeemableOnlyOnce() {
        val requests = OneUseRequests<String> { 10 }
        val token = requests.issue("selection")
        assertEquals("selection", requests.take(token))
        assertNull(requests.take(token))
    }

    @Test
    fun timeoutLockAndProcessDeathRevokeRequests() {
        var now = 0L
        val requests = OneUseRequests<Int> { now }
        val expired = requests.issue(1)
        now += 30_000
        assertNull(requests.take(expired))
        val locked = requests.issue(2)
        requests.revoke()
        assertNull(requests.take(locked))
        val lost = requests.issue(3)
        assertNull(OneUseRequests<Int> { now }.take(lost))
    }
}
