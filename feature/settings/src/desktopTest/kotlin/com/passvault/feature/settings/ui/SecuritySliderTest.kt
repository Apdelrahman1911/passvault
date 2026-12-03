package com.passvault.feature.settings.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.v2.runComposeUiTest
import com.passvault.feature.settings.presentation.SettingsViewModel
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class SecuritySliderTest {
    @Test
    fun `each security slider exposes its purpose and adjustable action`() = runComposeUiTest {
        setContent { SecuritySettingsScreen(SettingsViewModel.SettingsState(), {}) }
        for (label in listOf("Auto-lock", "Clipboard security")) {
            onNodeWithContentDescription(label)
                .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        }
    }
}
