package com.passvault.feature.settings.ui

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
                    onNodeWithTag("dev." + endpoint.name).performClick()
                    val confirm = onNodeWithText(if (arabic) "متابعة" else "Continue")
                    confirm.assertIsNotEnabled()
                    onNodeWithTag("dev.ack").performClick()
                    confirm.assertIsEnabled().performClick()
                }
                assertEquals(Endpoint.entries.toList(), activated)
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
