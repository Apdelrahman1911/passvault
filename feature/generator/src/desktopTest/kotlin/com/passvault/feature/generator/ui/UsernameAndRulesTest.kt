package com.passvault.feature.generator.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import com.passvault.core.designsystem.theme.PassVaultTheme
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class UsernameAndRulesTest {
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
                val holder = UsernameAndRules { error("Unexpected saved rule") }
                setContent {
                    val direction = if (arabic) LayoutDirection.Rtl else LayoutDirection.Ltr
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        PassVaultTheme(darkTheme = dark) {
                            Column { UsernameAndRulesSection(holder) }
                        }
                    }
                }
                onNodeWithText(if (arabic) "إنشاء اسم مستعار" else "Generate alias").performClick()
                assertTrue(holder.alias.result.isNotEmpty())
                onNodeWithText(if (arabic) "حفظ القاعدة" else "Save rule").assertIsNotEnabled()
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
