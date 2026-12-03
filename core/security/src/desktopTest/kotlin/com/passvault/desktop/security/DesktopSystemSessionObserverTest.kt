package com.passvault.desktop.security

import java.awt.Desktop
import java.awt.desktop.SystemEventListener
import java.awt.desktop.SystemSleepListener
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DesktopSystemSessionObserverTest {
    @Test
    fun `unsupported actions leave the focus policy available`() {
        DesktopSystemSessionObserver.install({ false }, { error("unsupported") }, {}, {}).use {
            assertFalse(it.hasNativeEvents)
        }
    }

    @Test
    fun `supported listener is removed exactly once`() {
        val installed = mutableListOf<SystemEventListener>()
        val removed = mutableListOf<SystemEventListener>()
        val observer = DesktopSystemSessionObserver.install(
            { it == Desktop.Action.APP_EVENT_SYSTEM_SLEEP },
            { installed.add(it) },
            { removed.add(it) },
            {},
        )
        assertTrue(observer.hasNativeEvents)
        assertIs<SystemSleepListener>(installed.single())
        observer.close()
        observer.close()
        assertEquals(installed, removed)
    }
}
