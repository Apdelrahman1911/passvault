package com.passvault.feature.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import kotlin.test.assertEquals
import kotlin.test.assertNull
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import com.passvault.core.designsystem.theme.PassVaultTheme
import java.util.Locale
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class DevicesTest {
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

                var revoked: String? = null
                val device = SyncDevice("peer", "Laptop", "Linux", "2026-12-01", "ABCD")
                val state = SyncDeviceState(devices = listOf(device))
                val actions = object : SyncDeviceActions {
                    override fun select(provider: SyncProvider) = error("Unexpected selection")
                    override fun pair() = error("Unexpected pairing")
                    override fun revoke(id: String) { revoked = id }
                    override fun resolve(id: String, resolution: SyncResolution) = error("Unexpected conflict")
                }
                setContent {
                    val direction = if (arabic) LayoutDirection.Rtl else LayoutDirection.Ltr
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        PassVaultTheme(darkTheme = dark) {
                            Column { SyncAndDevicesScreen(state, actions) }
                        }
                    }
                }
                val revoke = if (arabic) "إلغاء صلاحية الجهاز" else "Revoke device"
                onNodeWithText(revoke).performClick()
                assertNull(revoked)
                onNodeWithText(if (arabic) "إلغاء" else "Cancel").performClick()
                assertNull(revoked)
                onNodeWithText(revoke).performClick()
                onAllNodesWithText(revoke).onLast().performClick()
                assertEquals(device.id, revoked)
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
