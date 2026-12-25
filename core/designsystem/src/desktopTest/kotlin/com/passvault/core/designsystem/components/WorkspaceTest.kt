package com.passvault.core.designsystem.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import com.passvault.core.designsystem.theme.PassVaultTheme
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class WorkspaceTest {
    @Test fun expanded() = checkWorkspace(1024, 800)
    @Test fun medium() = checkWorkspace(600, 800)
    @Test fun belowExpanded() = checkWorkspace(1023, 800)
    @Test fun compact() = checkWorkspace(599, 844)
    @Test fun arabicExpanded() = checkWorkspace(1280, 800, rtl = true)

    private fun checkWorkspace(width: Int, height: Int, rtl: Boolean = false) =
        runDesktopComposeUiTest(width, height) {
            setContent {
                val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    AdaptiveVaultWorkspace(
                        rail = { Text("Rail") }, items = { Text("Index") },
                        inspector = { Text("Inspector") }, mobile = { Text("Mobile") },
                    )
                }
            }
            if (width < 600) {
                onNodeWithText("Mobile").assertIsDisplayed()
                onNodeWithText("Rail").assertDoesNotExist()
                onNodeWithText("Index").assertDoesNotExist()
            } else {
                onNodeWithText("Rail").assertIsDisplayed()
                onNodeWithText("Index").assertIsDisplayed()
                onNodeWithText("Mobile").assertDoesNotExist()
            }
            if (width >= 1024) {
                val rail = onNodeWithText("Rail").fetchSemanticsNode().boundsInRoot
                val items = onNodeWithText("Index").fetchSemanticsNode().boundsInRoot
                val detail = onNodeWithText("Inspector").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(if (rtl) rail.left > items.left && items.left > detail.left
                    else rail.left < items.left && items.left < detail.left)
            } else {
                onNodeWithText("Inspector").assertDoesNotExist()
            }
        }

    @Test
    fun keyboardSearchOpensHighlightedResult() = runDesktopComposeUiTest {
        var selected = ""
        setContent {
            var visible by remember { mutableStateOf(true) }
            if (visible) QuickAccessPalette(
                listOf("alpha", "beta", "alphabet").map { QuickAccessEntry(it, it) { selected = it } },
                onDismiss = { visible = false },
            )
        }
        val search = onNode(hasSetTextAction())
        search.performTextInput("alph")
        onNodeWithText("beta").assertDoesNotExist()
        search.performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.Enter)
        }
        kotlin.test.assertEquals("alphabet", selected)
    }

    @Test
    fun secretFieldExposesValueOnlyWhileRevealed() = runDesktopComposeUiTest {
        setContent {
            var visible by remember { mutableStateOf(false) }
            var copied by remember { mutableStateOf(false) }
            SecretFieldCard(
                label = "Password", revealedValue = if (visible) "Example" else null,
                onToggleReveal = { visible = !visible }, onCopy = { copied = true },
                modifier = Modifier.testTag("field"), status = "Strong", copied = copied,
            )
        }
        onNodeWithTag("field").assertIsDisplayed()
        onNodeWithText("Example").assertDoesNotExist()
        onNodeWithContentDescription("Show Password").performClick()
        onNodeWithText("Example").assertIsDisplayed()
        onNodeWithContentDescription("Copy Password").performClick()
        onNodeWithContentDescription("Copied").assertIsDisplayed()
        onNodeWithContentDescription("Hide Password").performClick()
        onNodeWithText("Example").assertDoesNotExist()
    }

    @Test fun alabasterControls() = checkControls(false, false, false)
    @Test fun obsidianControls() = checkControls(true, false, false)
    @Test fun accessibleLightControls() = checkControls(false, true, true)
    @Test fun accessibleDarkControls() = checkControls(true, true, true)

    @Test
    fun singleVaultHidesLockAllButton() = runDesktopComposeUiTest {
        val active = VaultChoice("test", "Personal", Color.Green, false)
        setContent {
            PassVaultTheme {
                VaultSwitcherBar(listOf(active), active, {}, {})
            }
        }
        onNodeWithText("Personal").assertIsDisplayed()
        onNodeWithContentDescription("Lock all vaults").assertDoesNotExist()
    }

    private fun checkControls(dark: Boolean, high: Boolean, rtl: Boolean) = runDesktopComposeUiTest {
        var opened = false
        val active = VaultChoice("test", "Personal", Color.Green, false)
        val secondary = VaultChoice("work", "Work", Color.Blue, false)
        setContent {
            PassVaultTheme(darkTheme = dark, highContrast = high, reducedMotion = high) {
                val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    var palette by remember { mutableStateOf(false) }
                    Column {
                        SecurityScoreRing(85)
                        ItemTypeBadge(VaultItemType.Login)
                        VaultSwitcherBar(listOf(active, secondary), active, {}, { palette = true })
                        if (palette) {
                            QuickAccessPalette(listOf(QuickAccessEntry("item", "Record") { opened = true })) {
                                palette = false
                            }
                        }
                    }
                }
            }
        }
        onNodeWithContentDescription("Security score: 85 out of 100").assertIsDisplayed()
        onNodeWithContentDescription("Login").assertIsDisplayed()
        onNodeWithText("Personal").assertIsDisplayed()
        onNodeWithContentDescription("Lock all vaults").performClick()
        onNodeWithText("Record").assertIsDisplayed().performClick()
        assertTrue(opened)
    }
}

@OptIn(ExperimentalTestApi::class)
class WorkspaceInputTest {
    @Test
    fun expandedSplitRespondsToKeyboardAndAccessibility() = runDesktopComposeUiTest(1200, 800) {
        var railWidth = 240.dp
        setContent {
            AdaptiveVaultWorkspace(
                rail = { Text("Rail") },
                items = { Text("Items") },
                inspector = { Text("Inspector") },
                mobile = { Text("Mobile") },
                onSplitWidthsChanged = { rail, _ -> railWidth = rail },
            )
        }
        val divider = onNodeWithContentDescription("Resize navigation pane")
        divider.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        divider.assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        runOnIdle { kotlin.test.assertEquals(256.dp, railWidth) }
        divider.performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        runOnIdle { kotlin.test.assertEquals(200.dp, railWidth) }
    }

    @Test
    fun doubleTextScaleCollapsesWorkspaceAtNominalExpandedWidth() = runDesktopComposeUiTest(1024, 640) {
        setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 2f)) {
                AdaptiveVaultWorkspace(
                    rail = { Text("Rail") },
                    items = { Text("Items") },
                    inspector = { Text("Inspector") },
                    mobile = { Text("Mobile") },
                )
            }
        }
        onNodeWithText("Mobile").assertIsDisplayed()
        onNodeWithText("Inspector").assertDoesNotExist()
    }

    @Test
    fun tabbedResultOpensOnEnter() = runDesktopComposeUiTest {
        var selected = ""
        setContent {
            QuickAccessPalette(
                listOf("alpha", "beta", "gamma").map { QuickAccessEntry(it, it) { selected = it } },
                onDismiss = {},
            )
        }
        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Tab) }
        onNodeWithText("alpha").performKeyInput { pressKey(Key.Tab) }
        onNodeWithText("beta").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        kotlin.test.assertEquals("beta", selected)
    }
}
