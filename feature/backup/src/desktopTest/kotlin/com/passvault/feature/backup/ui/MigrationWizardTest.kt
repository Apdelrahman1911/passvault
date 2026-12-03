package com.passvault.feature.backup.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performScrollTo
import com.passvault.core.designsystem.text.UiText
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

    @Test
    fun pendingImportKeepsPreviewUntilCompletion() = runComposeUiTest {
        lateinit var finish: (MigrationResult<UiText?>) -> Unit
        val wizard = MigrationWizard(object : MigrationActions {
            override fun chooseAndPreview(
                format: MigrationFormat,
                policy: ConflictPolicy,
                result: (MigrationPreview?) -> Unit,
            ) = result(MigrationPreview(emptyMap(), 0, 0, "plan"))

            override fun commit(planId: String) = error("Expected result-aware import")
            override fun reauthenticateAndExport() = error("Unexpected export")
            override fun commit(planId: String, result: (MigrationResult<UiText?>) -> Unit) {
                assertEquals("plan", planId)
                finish = result
            }
        })
        wizard.preview()
        setContent {
            PassVaultTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { MigrationWizardScreen(wizard) }
            }
        }
        runOnIdle { wizard.commit() }
        onNodeWithTag("migration.progress").assertExists()
        onNodeWithTag("migration.status").assertTextContains("Importing vault items…")
        runOnIdle {
            assertEquals("plan", wizard.state.preview?.planId)
            finish(MigrationResult.Completed(UiText.Dynamic("Imported 1 item")))
        }
        onNodeWithTag("migration.progress").assertDoesNotExist()
        onNodeWithTag("migration.status").assertTextContains("Import complete.")
        onNodeWithTag("migration.completion").assertTextContains("Imported 1 item")
    }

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
                            Column(Modifier.verticalScroll(rememberScrollState())) { MigrationWizardScreen(wizard) }
                        }
                    }
                }
                onNodeWithText(if (arabic) "تصدير بنص صريح" else "Export plaintext").performScrollTo().performClick()
                val confirm = onNodeWithText(if (arabic) "متابعة" else "Continue")
                confirm.assertIsNotEnabled()
                val checkbox = onNodeWithTag("migration.ack")
                checkbox.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
                checkbox.assertTextContains(if (arabic) "أفهم المخاطر" else "I understand the risk")
                checkbox.assertIsOff().performClick()
                checkbox.assertIsOn()
                confirm.assertIsEnabled().performClick()
                assertEquals(1, exports)
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
