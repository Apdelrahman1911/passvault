package com.passvault.feature.settings.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import com.passvault.feature.settings.presentation.SettingsViewModel
import kotlin.test.Test
import kotlin.test.assertEquals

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

    @Test
    fun `auto lock slider steps with arrow keys when focused`() = runComposeUiTest {
        var latestTimeout = 5
        setContent {
            SecuritySettingsScreen(
                state = SettingsViewModel.SettingsState(autoLockTimeoutMinutes = latestTimeout),
                onEvent = { event ->
                    if (event is SettingsViewModel.SettingsEvent.OnAutoLockTimeoutChanged) {
                        latestTimeout = event.minutes
                    }
                },
            )
        }
        onNodeWithContentDescription("Auto-lock")
            .requestFocus()
            .performKeyInput { pressKey(Key.DirectionRight) }
        assertEquals(6, latestTimeout)
    }
}
