package com.passvault.core.designsystem.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

private val alabasterStatus = SecurityStatusColors(
    strong = Color(0xFF106344), moderate = Color(0xFF774E08), weak = Color(0xFF99302D),
    breached = Color(0xFF902348), expiring = Color(0xFF774E08), synced = Color(0xFF116448),
    offline = Color(0xFF475853), locked = Color(0xFF172725),
)

private val obsidianStatus = SecurityStatusColors(
    strong = Color(0xFF86DCB0), moderate = Color(0xFFF4C674), weak = Color(0xFFFFABA4),
    breached = Color(0xFFFFABC8), expiring = Color(0xFFF4C674), synced = Color(0xFF83DBB4),
    offline = Color(0xFFB4C6C0), locked = Color(0xFFEDF4ED),
)

internal fun securityColors(dark: Boolean) = if (dark) obsidianStatus else alabasterStatus

val LocalPassVaultExtendedColors = staticCompositionLocalOf { alabasterStatus }

internal fun highContrastScheme(base: ColorScheme, dark: Boolean): ColorScheme {
    val paper = if (dark) Color.Black else Color.White
    val ink = if (dark) Color.White else Color.Black
    return base.copy(
        background = paper, onBackground = ink, surface = paper, onSurface = ink,
        primary = ink, onPrimary = paper, secondary = ink, onSecondary = paper,
        tertiary = ink, onTertiary = paper, error = ink, onError = paper,
        surfaceVariant = paper, onSurfaceVariant = ink, outline = ink, outlineVariant = ink,
        primaryContainer = paper, onPrimaryContainer = ink, secondaryContainer = paper,
        onSecondaryContainer = ink, tertiaryContainer = paper, onTertiaryContainer = ink,
        errorContainer = paper, onErrorContainer = ink, surfaceContainerLowest = paper,
        surfaceContainerLow = paper, surfaceContainer = paper, surfaceContainerHigh = paper,
        surfaceContainerHighest = paper, inverseSurface = ink, inverseOnSurface = paper,
        inversePrimary = paper, surfaceTint = ink, surfaceDim = paper, surfaceBright = paper,
        primaryFixed = paper, primaryFixedDim = paper,
        onPrimaryFixed = ink, onPrimaryFixedVariant = ink,
        secondaryFixed = paper, secondaryFixedDim = paper,
        onSecondaryFixed = ink, onSecondaryFixedVariant = ink,
        tertiaryFixed = paper, tertiaryFixedDim = paper,
        onTertiaryFixed = ink, onTertiaryFixedVariant = ink,
    )
}
