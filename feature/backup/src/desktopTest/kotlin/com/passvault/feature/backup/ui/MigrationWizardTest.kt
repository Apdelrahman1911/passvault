package com.passvault.feature.backup.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import com.passvault.core.designsystem.theme.PassVaultTheme
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class MigrationWizardTest {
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
                var exports = 0
                val wizard = MigrationWizard(object : MigrationActions {
                    override fun reauthenticateAndExport() { exports++ }
                    override fun commit(planId: String) = error("Unexpected commit")
                    override fun chooseAndPreview(
                        format: MigrationFormat,
                        policy: ConflictPolicy,
                        result: (MigrationPreview?) -> Unit,
                    ) = error("Unexpected file request")
                })
                setContent {
                    val direction = if (arabic) LayoutDirection.Rtl else LayoutDirection.Ltr
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        PassVaultTheme(darkTheme = dark) {
                            Column { MigrationWizardScreen(wizard) }
                        }
                    }
                }
                onNodeWithText(if (arabic) "تصدير بنص صريح" else "Export plaintext").performClick()
                val confirm = onNodeWithText(if (arabic) "متابعة" else "Continue")
                confirm.assertIsNotEnabled()
                onNodeWithTag("migration.ack").performClick()
                confirm.assertIsEnabled().performClick()
                assertEquals(1, exports)
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
