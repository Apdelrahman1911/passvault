package com.passvault.core.designsystem.theme

import androidx.compose.ui.graphics.Color

/** Alabaster and Obsidian Material roles. */

internal val PrimaryLight = Color(0xFF0F766E)
internal val OnPrimaryLight = Color(0xFFFFFFFF)
internal val PrimaryContainerLight = Color(0xFFCCFBF1)
internal val OnPrimaryContainerLight = Color(0xFF103C38)

internal val SecondaryLight = Color(0xFF4F46E5)
internal val OnSecondaryLight = Color(0xFFFFFFFF)
internal val SecondaryContainerLight = Color(0xFFE0E7FF)
internal val OnSecondaryContainerLight = Color(0xFF222152)

internal val TertiaryLight = Color(0xFF755B2C)
internal val OnTertiaryLight = Color(0xFFFFFFFF)
internal val TertiaryContainerLight = Color(0xFFF1E5CA)
internal val OnTertiaryContainerLight = Color(0xFF2B210E)

internal val ErrorLight = Color(0xFFA33E45)
internal val OnErrorLight = Color(0xFFFFFFFF)
internal val ErrorContainerLight = Color(0xFFF5DFE0)
internal val OnErrorContainerLight = Color(0xFF3C1014)

internal val SuccessLight = Color(0xFF496442)
internal val OnSuccessLight = Color(0xFFFFFFFF)
internal val SuccessContainerLight = Color(0xFFDDE8D8)
internal val OnSuccessContainerLight = Color(0xFF142210)

internal val WarningLight = Color(0xFF805C1F)
internal val OnWarningLight = Color(0xFFFFFFFF)
internal val WarningContainerLight = Color(0xFFF3E3C4)
internal val OnWarningContainerLight = Color(0xFF2C1D08)

internal val BackgroundLight = Color(0xFFF7F8FA)
internal val OnBackgroundLight = Color(0xFF20242B)
internal val SurfaceLight = Color(0xFFFFFFFF)
internal val OnSurfaceLight = Color(0xFF20242B)
internal val SurfaceVariantLight = Color(0xFFE6EAF0)
internal val OnSurfaceVariantLight = Color(0xFF434C5A)
internal val OutlineLight = Color(0xFF777872)
internal val OutlineVariantLight = Color(0xFFD2D1C8)

internal val InverseSurfaceLight = Color(0xFF20211E)
internal val InverseOnSurfaceLight = Color(0xFFF7F5ED)
internal val InversePrimaryLight = Color(0xFFDDE4D4)

internal val ScrimLight = Color(0x99000000)

internal val SurfaceContainerLowestLight = Color(0xFFFFFFFF)
internal val SurfaceContainerLowLight = Color(0xFFFFFFFF)
internal val SurfaceContainerLight = Color(0xFFF1F3F6)
internal val SurfaceContainerHighLight = Color(0xFFE8ECF1)
internal val SurfaceContainerHighestLight = Color(0xFFE0E5EC)


internal val PrimaryDark = Color(0xFF10B981)
internal val OnPrimaryDark = Color(0xFF031D16)
internal val PrimaryContainerDark = Color(0xFF114239)
internal val OnPrimaryContainerDark = Color(0xFFAFF3D9)

internal val SecondaryDark = Color(0xFFBBB9FF)
internal val OnSecondaryDark = Color(0xFF293326)
internal val SecondaryContainerDark = Color(0xFF383666)
internal val OnSecondaryContainerDark = Color(0xFFDDE9D5)

internal val TertiaryDark = Color(0xFFE0C58D)
internal val OnTertiaryDark = Color(0xFF3B2E13)
internal val TertiaryContainerDark = Color(0xFF55451F)
internal val OnTertiaryContainerDark = Color(0xFFF5E1B7)

internal val ErrorDark = Color(0xFFFFB4B7)
internal val OnErrorDark = Color(0xFF65000A)
internal val ErrorContainerDark = Color(0xFF6C2E33)
internal val OnErrorContainerDark = Color(0xFFFFDADC)

internal val SuccessDark = Color(0xFFB9D1AF)
internal val OnSuccessDark = Color(0xFF263C21)
internal val SuccessContainerDark = Color(0xFF34472F)
internal val OnSuccessContainerDark = Color(0xFFD4EACB)

internal val WarningDark = Color(0xFFE7C27F)
internal val OnWarningDark = Color(0xFF432E0A)
internal val WarningContainerDark = Color(0xFF59431E)
internal val OnWarningContainerDark = Color(0xFFFFE1A9)

internal val BackgroundDark = Color(0xFF0B0F17)
internal val OnBackgroundDark = Color(0xFFEFF2F7)
internal val SurfaceDark = Color(0xFF131A26)
internal val OnSurfaceDark = Color(0xFFEFF2F7)
internal val SurfaceVariantDark = Color(0xFF1B2433)
internal val OnSurfaceVariantDark = Color(0xFFC1CAD8)
internal val OutlineDark = Color(0xFF92938B)
internal val OutlineVariantDark = Color(0xFF45536A)

internal val InverseSurfaceDark = Color(0xFFF0EFE7)
internal val InverseOnSurfaceDark = Color(0xFF252620)
internal val InversePrimaryDark = Color(0xFF4B5945)

internal val ScrimDark = Color(0xB3000000)

internal val SurfaceContainerLowestDark = Color(0xFF0B0F17)
internal val SurfaceContainerLowDark = Color(0xFF131A26)
internal val SurfaceContainerDark = Color(0xFF1B2433)
internal val SurfaceContainerHighDark = Color(0xFF242E40)
internal val SurfaceContainerHighestDark = Color(0xFF303B50)


object VaultKeeperColors {
    // Password strength colors keep explicit hue differences for non-text status indicators.
    val VeryWeak = Color(0xFFB83E46)
    val Weak = Color(0xFFB65B35)
    val Fair = Color(0xFF9A742B)
    val Good = Color(0xFF64764F)
    val Strong = Color(0xFF4C7247)
    val VeryStrong = Color(0xFF37683F)

    // Security status colors
    val Secure = Color(0xFF4C7247)
    val AtRisk = Color(0xFFB83E46)
    val Warning = Color(0xFF9A742B)
    val Info = Color(0xFF596452)

    // Password mask color
    val MaskCharacter = Color(0xFF8B8C85)
}
