package com.passvault.feature.credential.ui

import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.TotpConfiguration
import com.passvault.core.domain.model.SensitiveText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import com.passvault.core.domain.model.PasswordHistoryEntry
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.testing.TestData
import com.passvault.feature.credential.presentation.CredentialViewModel
import com.passvault.feature.credential.ui.components.FolderSelector
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class CredentialAccessibilityTest {
    @Test
    fun `old passwords show a warning and codes retain LTR order`() = runComposeUiTest {
        val credentialId = CredentialId("rtl-example")
        val state = CredentialViewModel.CredentialState(
            passwordHealth = PasswordHealth.UNKNOWN.copy(isOld = true),
            totpConfiguration = TotpConfiguration(SensitiveText.from("seed")),
            isLoading = false,
            currentTotpCode = "123456",
        )
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                CredentialDetailScreen(state, credentialId, {}, {})
            }
        }
        onNodeWithText("This credential needs attention in Password health.").assertExists()
        val code = onNodeWithText("123 456").fetchSemanticsNode()
        assertEquals(LayoutDirection.Ltr, code.layoutInfo.layoutDirection)
    }

    @Test
    fun `history expansion keeps values masked until revealed and collapse hides them again`() = runComposeUiTest {
        val entry = PasswordHistoryEntry(SensitiveText.from("previous fixture"), TestData.now)
        val state = CredentialViewModel.CredentialState(passwordHistory = listOf(entry))
        var event: CredentialViewModel.CredentialEvent? = null
        setContent { CredentialDetailScreen(state, CredentialId("fixture"), { event = it }, {}) }
        onNodeWithText("previous fixture").assertDoesNotExist()
        onNodeWithTag("credential.history").performClick()
        onNodeWithText(entry.changedAt.toString()).assertExists()
        onNodeWithText("previous fixture").assertDoesNotExist()
        onNodeWithTag("credential.history.copy.0").performClick()
        assertEquals(CredentialViewModel.CredentialEvent.OnCopyHistory(0), event)
        onNodeWithText("previous fixture").assertDoesNotExist()
        onNodeWithTag("credential.reveal").performClick()
        onNodeWithText("previous fixture").assertExists()
        onNodeWithTag("credential.history").performClick()
        onNodeWithTag("credential.history").performClick()
        onNodeWithText("previous fixture").assertDoesNotExist()
    }

    @Test
    fun `folder list loads distant options by key`() = runComposeUiTest {
        val folders = List(500) { TestData.folder(id = "id-$it", name = "Folder $it") }
        var selected = ""
        setContent {
            FolderSelector(folders, null, false, false, { selected = it?.value.orEmpty() })
        }
        onNodeWithText("No folder").performClick()
        onNodeWithText("Folder 499").assertDoesNotExist()
        onNode(hasScrollToIndexAction()).performScrollToKey("id-499")
        onNodeWithText("Folder 499").performClick()
        assertEquals("id-499", selected)
    }
}
