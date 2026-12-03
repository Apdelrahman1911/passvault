package com.passvault.feature.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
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
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class EndpointConsentTest {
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
                val activated = mutableListOf<Endpoint>()
                val actions = object : DeveloperActions {
                    override fun setEndpoint(endpoint: Endpoint, enabled: Boolean) {
                        assertTrue(enabled)
                        activated += endpoint
                    }
                    override fun setKeyPolicy(fingerprint: String, policy: KeyPolicy) = error("Unexpected key")
                }
                setContent {
                    val direction = if (arabic) LayoutDirection.Rtl else LayoutDirection.Ltr
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        PassVaultTheme(darkTheme = dark) {
                            Column { DeveloperToolsScreen(DeveloperState(auditActive = true), actions) }
                        }
                    }
                }
                Endpoint.entries.forEach { endpoint ->
                    val toggle = onNodeWithTag("dev." + endpoint.name)
                    toggle.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
                    toggle.assertIsOff().performClick()
                    val confirm = onNodeWithText(if (arabic) "متابعة" else "Continue")
                    confirm.assertIsNotEnabled()
                    val checkbox = onNodeWithTag("dev.ack")
                    checkbox.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
                    checkbox.assertTextContains(if (arabic) "أفهم المخاطر" else "I understand the risk")
                    checkbox.assertIsOff().performClick()
                    checkbox.assertIsOn()
                    confirm.assertIsEnabled().performClick()
                }
                assertEquals(Endpoint.entries.toList(), activated)
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
