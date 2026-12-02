package com.passvault.android.widget

import com.passvault.core.domain.model.SessionId
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.LockReason
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PassVaultWidgetPolicyTest {
    @Test
    fun presentationPermitsOnlyTwoFieldlessStates() {
        assertEquals(listOf("LOCKED", "UNLOCKED"), WidgetPresentationPolicy.entries.map { it.name })
        assertTrue(WidgetPresentationPolicy::class.java.declaredFields.all { Modifier.isStatic(it.modifiers) })
    }

    @Test
    fun transitionalStatesAlwaysRenderLocked() {
        val states = listOf(
            VaultSessionState.Uninitialized, VaultSessionState.Unlocking,
            VaultSessionState.Locking(LockReason.Manual), VaultSessionState.Locked(),
        )
        states.forEach { assertEquals(WidgetPresentationPolicy.LOCKED, WidgetPresentationPolicy.fromSession(it)) }
        val unlocked = VaultSessionState.Unlocked(SessionId("sensitive-session-identifier"))
        assertEquals(WidgetPresentationPolicy.UNLOCKED, WidgetPresentationPolicy.fromSession(unlocked))
    }

    @Test
    fun actionsRequireAnExactMatchingExtra() {
        assertEquals(3, WidgetAction.entries.map { it.wireName }.distinct().size)
        WidgetAction.entries.forEach {
            assertEquals(it, WidgetAction.parse(it.wireName, it.wireName))
            assertNull(WidgetAction.parse(it.wireName, null))
            assertNull(WidgetAction.parse(it.wireName, "item-id"))
        }
        assertNull(WidgetAction.parse("item-id", "item-id"))
    }
}
