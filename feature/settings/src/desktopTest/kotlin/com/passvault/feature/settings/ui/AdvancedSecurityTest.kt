package com.passvault.feature.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import com.passvault.core.designsystem.theme.PassVaultTheme
import java.util.Locale
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class AdvancedSecurityTest {
    @Test
    fun light() = exercise(dark = false, arabic = false)

    @Test
    fun dark() = exercise(dark = true, arabic = false)

    @Test
    fun arabic() = exercise(dark = false, arabic = true)

    private fun exercise(dark: Boolean, arabic: Boolean) {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag(if (arabic) "ar" else "en"))
            runComposeUiTest {

                val events = mutableListOf<SecurityCommand>()
                setContent {
                    val direction = if (arabic) LayoutDirection.Rtl else LayoutDirection.Ltr
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        PassVaultTheme(darkTheme = dark) {
                            Column { AdvancedSecurityScreen(AdvancedSecurityState()) { events += it } }
                        }
                    }
                }
                onNodeWithText(if (arabic) "لم يتم التحقق من السلسلة" else "Chain unverified").assertExists()
                onNodeWithText(if (arabic) "تدوير مفتاح تشفير الخزنة" else "Rotate vault encryption key")
                    .performClick()
                assertTrue(events.isEmpty())
                onAllNodesWithText(if (arabic) "متابعة" else "Continue").onLast().performClick()
                assertEquals<SecurityCommand>(SecurityCommand.ReauthenticateAndRotate, events.single())
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
