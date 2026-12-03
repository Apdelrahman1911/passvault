package com.passvault.core.designsystem.components

import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ErrorStateTest {
    @Test
    fun `retry remains reachable in a short viewport`() = runComposeUiTest {
        var retried = false
        setContent { ErrorState({ retried = true }, Modifier.height(96.dp)) }
        onNodeWithText("Retry").performScrollTo().assertIsDisplayed().performClick()
        assertTrue(retried)
    }
}
