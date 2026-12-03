package com.passvault.core.designsystem

import androidx.compose.ui.graphics.Color
import com.passvault.core.designsystem.components.QuickAccessEntry
import com.passvault.core.designsystem.components.VaultChoice
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.workspace_quick_access
import com.passvault.core.designsystem.text.UiText
import kotlin.test.Test
import kotlin.test.assertFalse

class RedactedDisplayModelsTest {
    @Test
    fun stringRepresentationsOmitUserData() {
        val sensitive = "private-example"
        val models = listOf(
            UiText.Dynamic(sensitive),
            UiText.Resource(Res.string.workspace_quick_access, listOf(sensitive)),
            QuickAccessEntry(sensitive, sensitive) {},
            VaultChoice(sensitive, sensitive, Color.Black, false),
        )
        models.forEach { assertFalse(sensitive in it.toString()) }
    }
}
