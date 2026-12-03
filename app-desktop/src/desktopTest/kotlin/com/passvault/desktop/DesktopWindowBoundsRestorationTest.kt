package com.passvault.desktop

import java.awt.Rectangle
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopWindowBoundsRestorationTest {

    private val primary = Rectangle(0, 0, 1920, 1080)
    private val leftMonitor = Rectangle(-1920, 0, 1920, 1080)
    private val topMonitor = Rectangle(0, -1080, 1920, 1080)
    private val rightMonitor = Rectangle(1920, 0, 2560, 1440)

    @Test
    fun `preserves window saved on secondary monitors to the left, above, and right`() {
        val workAreas = listOf(primary, leftMonitor, topMonitor, rightMonitor)

        val restoredLeft = resolveRestoredWindowBounds(-1600, 120, 1200, 800, workAreas)
        assertEquals(Rectangle(-1600, 120, 1200, 800), restoredLeft)

        val restoredTop = resolveRestoredWindowBounds(200, -900, 1200, 800, workAreas)
        assertEquals(Rectangle(200, -900, 1200, 800), restoredTop)

        val restoredRight = resolveRestoredWindowBounds(2200, 200, 1400, 900, workAreas)
        assertEquals(Rectangle(2200, 200, 1400, 900), restoredRight)
    }

    @Test
    fun `falls back to primary monitor when previously saved monitor is disconnected`() {
        val restored = resolveRestoredWindowBounds(3000, 200, 1200, 800, listOf(primary))
        assertEquals(1920 - 1200, restored.x)
        assertEquals(200, restored.y)
        assertEquals(1200, restored.width)
        assertEquals(800, restored.height)
    }
}
