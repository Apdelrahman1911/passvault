package com.passvault.core.designsystem.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.theme.PassVaultTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalTestApi::class)
class EditorialTabsTest {
    @Test
    fun compactGenerator() = checkTabs(listOf("Password", "Passphrase", "Username"))

    @Test
    fun compactArabicGenerator() = checkTabs(listOf("كلمة المرور", "عبارة المرور", "اسم المستخدم"), rtl = true)

    @Test
    fun compactArabicBackup() = checkTabs(listOf("إنشاء نسخة احتياطية", "استعادة نسخة احتياطية"), rtl = true)

    @Test
    fun compactBackup() = checkTabs(listOf("Create backup", "Restore backup"))

    @Test
    fun phoneGenerator() = checkTabs(listOf("Password", "Passphrase", "Username"), width = 390)

    @Test
    fun desktopGenerator() = checkTabs(listOf("Password", "Passphrase", "Username"), width = 760)

    private fun checkTabs(labels: List<String>, width: Int = 320, rtl: Boolean = false) =
        runDesktopComposeUiTest(width, 640) {
            var selected = 0
            setContent {
                val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    PassVaultTheme(darkTheme = true) {
                        Column(Modifier.padding(horizontal = 20.dp)) {
                            EditorialTabs(labels, selected, tag = { "mode.$it" }) { selected = it }
                        }
                    }
                }
            }
            val heights = labels.mapIndexed { index, label ->
                val tab = onNodeWithTag("mode.$index")
                val node = tab.fetchSemanticsNode()
                assertEquals(Role.Tab, node.config[SemanticsProperties.Role])
                val layouts = mutableListOf<TextLayoutResult>()
                onNodeWithText(label, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                assertEquals(1, layout.lineCount)
                assertFalse(layout.isLineEllipsized(0), "$label in ${layout.size}")
                assertFalse(layout.didOverflowWidth, "$label in ${layout.size}")
                tab.performClick()
                assertEquals(index, selected)
                node.boundsInRoot.height
            }
            assertEquals(1, heights.distinct().size)
        }
}
