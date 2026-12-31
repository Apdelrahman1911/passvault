package com.passvault.feature.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.passvault.core.designsystem.theme.PassVaultTheme
import com.passvault.core.domain.mcp.IssuedMcpToken
import com.passvault.core.domain.mcp.McpPermissionPreset
import com.passvault.core.domain.mcp.McpTokenSummary
import com.passvault.core.domain.mcp.McpTokenTtl
import com.passvault.core.domain.model.SensitiveText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class McpAccessScreenTest {

    private class FakeMcpActions(private val state: MutableState<McpAccessState>) : McpAccessActions {
        var issuedName = ""
        var issuedTtl: McpTokenTtl? = null
        var copiedSnippet = ""
        var revokedId = ""

        override suspend fun issueToken(
            name: String,
            ttl: McpTokenTtl,
            preset: McpPermissionPreset,
            folderId: String?,
            masterPassword: SensitiveText,
        ): Result<IssuedMcpToken> {
            issuedName = name
            issuedTtl = ttl
            masterPassword.clear()
            val summary = McpTokenSummary(
                "tok-1", name, preset, preset.scopes, listOf("legacy"), folderId,
                1L, ttl.durationMillis, null, 0L, false, false,
            )
            state.value = state.value.copy(
                tokens = listOf(
                    McpTokenDisplay(
                        "tok-1", name, preset, listOf("legacy"), null, 1L, null, null, 0L, false, false,
                    ),
                ),
            )
            return Result.success(IssuedMcpToken(summary, SensitiveText.from("pvm1_synthetic_test_token")))
        }

        override suspend fun revokeToken(tokenId: String): Result<Unit> {
            revokedId = tokenId
            state.value = state.value.copy(tokens = emptyList())
            return Result.success(Unit)
        }

        override suspend fun revokeAllTokens(): Result<Unit> = Result.success(Unit)
        override suspend fun copySensitiveToken(token: SensitiveText): Boolean = true
        override fun copyPlainText(text: String) { copiedSnippet = text }
        override fun refresh() = Unit
    }

    @Test
    fun `mcp access screen creates reveals copies and revokes tokens cleanly`() = runComposeUiTest {
        val state = mutableStateOf(
            McpAccessState(
                executablePath = "/opt/passvault/bin/passvault-mcp",
                clientOptions = listOf(
                    McpClientOption("CLAUDE_CODE", "Claude Code", ".mcp.json", """{"mcpServers":{}}"""),
                    McpClientOption("CODEX", "Codex", "~/.codex/config.toml", "[mcp_servers.passvault]"),
                ),
            ),
        )
        val actions = FakeMcpActions(state)
        setContent { PassVaultTheme { Column { McpAccessScreen(state.value, actions) } } }

        onNodeWithTag("mcp.tokenName").performTextInput("Claude Code")
        onNodeWithTag("mcp.ttl").performClick()
        onNodeWithText("Never expires").performClick()
        onNodeWithTag("mcp.create").performClick()
        onNodeWithTag("mcp.confirmPassword").performTextInput("MasterPass123!")
        onNodeWithTag("mcp.confirmSubmit").performClick()

        assertEquals("Claude Code", actions.issuedName)
        assertEquals(McpTokenTtl.NEVER, actions.issuedTtl)
        onNodeWithTag("mcp.revealDialog").assertIsDisplayed()
        onNodeWithTag("mcp.revealDone").performClick()

        onNodeWithTag("mcp.copyConfig").performClick()
        assertTrue(actions.copiedSnippet.contains("mcpServers"))
        onNodeWithTag("mcp.revoke.tok-1").performClick()
        assertEquals("tok-1", actions.revokedId)
    }
}
