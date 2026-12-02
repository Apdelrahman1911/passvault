package com.passvault.shared.navigation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GeneratedPasswordHandoffTest {
    @Test
    fun `only the latest password can be consumed once and locking drops pending values`() {
        val handoff = GeneratedPasswordHandoff()
        handoff.store("first")
        handoff.store("second")
        assertEquals("second", handoff.consume())
        assertNull(handoff.consume())
        handoff.store("third")
        handoff.clearForLock()
        assertNull(handoff.consume())
    }
}
