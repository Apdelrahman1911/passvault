package com.passvault.core.designsystem.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ThemeColorSchemeTest {
    @Test
    fun darkThemeUsesObsidianCanvasForEveryAccent() {
        PassVaultAccent.entries.forEach { accent ->
            val scheme = colorSchemeFor(darkTheme = true, accent = accent)
            assertEquals(Color.Black, scheme.background)
            assertEquals(Color.Black, scheme.surfaceContainerLowest)
        }
    }

    @Test
    fun everyAccentHasDistinctLightAndDarkPrimaryColors() {
        val lightColors = PassVaultAccent.entries.map { colorSchemeFor(false, it).primary }
        val darkColors = PassVaultAccent.entries.map { colorSchemeFor(true, it).primary }

        assertEquals(PassVaultAccent.entries.size, lightColors.distinct().size)
        assertEquals(PassVaultAccent.entries.size, darkColors.distinct().size)
    }

    @Test
    fun textAndControlRolesMeetContrastTargetsAcrossThemes() {
        for (dark in listOf(false, true)) for (high in listOf(false, true)) {
            val threshold = if (high) 7.0 else MIN_TEXT_CONTRAST
            val extended = extendedColorsFor(dark, high)
            val status = securityColors(dark)
            for (accent in PassVaultAccent.entries) {
                val s = colorSchemeFor(dark, accent, high)
                val textPairs = listOf(
                    s.onPrimary to s.primary, s.onPrimaryContainer to s.primaryContainer,
                    s.onSecondary to s.secondary, s.onSecondaryContainer to s.secondaryContainer,
                    s.onTertiary to s.tertiary, s.onTertiaryContainer to s.tertiaryContainer,
                    s.onError to s.error, s.onErrorContainer to s.errorContainer,
                    s.onBackground to s.background, s.onSurfaceVariant to s.surfaceVariant,
                    s.inverseOnSurface to s.inverseSurface, s.inversePrimary to s.inverseSurface,
                    s.onPrimaryFixed to s.primaryFixed, s.onPrimaryFixed to s.primaryFixedDim,
                    s.onPrimaryFixedVariant to s.primaryFixed, s.onPrimaryFixedVariant to s.primaryFixedDim,
                    s.onSecondaryFixed to s.secondaryFixed, s.onSecondaryFixed to s.secondaryFixedDim,
                    s.onSecondaryFixedVariant to s.secondaryFixed, s.onSecondaryFixedVariant to s.secondaryFixedDim,
                    s.onTertiaryFixed to s.tertiaryFixed, s.onTertiaryFixed to s.tertiaryFixedDim,
                    s.onTertiaryFixedVariant to s.tertiaryFixed, s.onTertiaryFixedVariant to s.tertiaryFixedDim,
                    extended.onSuccess to extended.success, extended.onSuccessContainer to extended.successContainer,
                    extended.onWarning to extended.warning, extended.onWarningContainer to extended.warningContainer,
                )
                val surfaces = listOf(s.surface, s.surfaceContainerLowest, s.surfaceContainerLow,
                    s.surfaceContainer, s.surfaceContainerHigh, s.surfaceContainerHighest)
                val statusText = listOf(status.strong, status.moderate, status.weak, status.breached,
                    status.expiring, status.synced, status.offline, status.locked)
                for ((ink, fill) in textPairs + surfaces.flatMap { surface ->
                    (statusText + listOf(s.onSurface, s.onSurfaceVariant)).map { it to surface }
                }) {
                    val ratio = contrastRatio(ink, fill)
                    assertTrue(ratio >= threshold, "$ink on $fill is $ratio for $accent dark=$dark high=$high")
                }
                assertTrue(contrastRatio(s.outline, s.surface) >= 3.0)
            }
        }
    }

    private fun contrastRatio(first: Color, second: Color): Double {
        val firstLuminance = first.relativeLuminance()
        val secondLuminance = second.relativeLuminance()
        return (max(firstLuminance, secondLuminance) + 0.05) /
            (min(firstLuminance, secondLuminance) + 0.05)
    }

    private fun Color.relativeLuminance(): Double =
        0.2126 * red.toDouble().linearized() +
            0.7152 * green.toDouble().linearized() +
            0.0722 * blue.toDouble().linearized()

    private fun Double.linearized(): Double =
        if (this <= 0.04045) this / 12.92 else ((this + 0.055) / 1.055).pow(2.4)

    private companion object {
        const val MIN_TEXT_CONTRAST = 4.5
    }
}
