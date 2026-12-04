package com.passvault.desktop

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopDialogTextTest {
    @Test
    fun `Arabic isolates identifiers and removes injected bidi formatting`() {
        val arabic = DesktopDialogText(Locale.forLanguageTag("ar"))
        assertEquals("سماح", arabic.text("Allow", "سماح"))
        assertEquals("\u2066https://example.com\u2069", arabic.identifier("https://exam\u202Eple.com"))
    }

    @Test
    fun `English keeps identifiers in their original direction`() {
        val english = DesktopDialogText(Locale.ENGLISH)
        assertEquals("Allow", english.text("Allow", "سماح"))
        assertEquals("https://example.com", english.identifier("https://example.com"))
    }
}
