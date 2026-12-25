package com.passvault.core.designsystem.components

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SwitchColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import io.github.nativra.ui.ExperimentalNativraUiApi
import io.github.nativra.ui.dropdown.AdaptiveDropDownItem
import io.github.nativra.ui.dropdown.AdaptiveDropDownSection

/**
 * Platform-adaptive dropdown menu.
 *
 * - iOS: genuine native UIKit `UIMenu` anchored via a transparent `UIButton` overlay
 *   (`placedAsOverlay = true`) with post-dismissal `CAMetalLayer` redraw synchronization.
 * - Android / Desktop: Compose Material 3 `DropdownMenu`.
 */
@OptIn(ExperimentalNativraUiApi::class)
@Suppress("LongParameterList")
@Composable
expect fun BoxScope.PassVaultAdaptiveDropDown(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    iosItems: List<AdaptiveDropDownItem>,
    modifier: Modifier = Modifier,
    anchorAlignment: Alignment = Alignment.BottomStart,
    iosSections: List<AdaptiveDropDownSection> = emptyList(),
    materialContent: @Composable ColumnScope.() -> Unit,
)

/**
 * Platform-adaptive compact UTC date picker.
 *
 * - iOS: genuine native `UIDatePicker` (`UIDatePickerStyleCompact`) with transparent background
 *   (`placedAsOverlay = true`) and tight intrinsic pill sizing (workaround for Nativra/Nativra#185).
 * - Android / Desktop: Material 3 compact date picker button + dialog.
 */
@Suppress("LongParameterList")
@Composable
expect fun PassVaultCompactDatePicker(
    selectedDateMillis: Long,
    onDateSelected: (Long) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    placeholder: String = "",
    confirmText: String = "OK",
    dismissText: String = "Cancel",
)

/**
 * Platform-adaptive modal sheet/dialog for forms and rich content.
 *
 * - iOS: genuine native `UIModalPresentationPageSheet` (`AdaptiveBottomSheet`) with an Apple-style
 *   top navigation header (`dismissAction` | `title` | `confirmAction`) and scrollable body.
 * - Android / Desktop: Material 3 `AlertDialog` with consistent viewport padding and test tags.
 */
@Suppress("LongParameterList")
@Composable
expect fun PassVaultAdaptiveSheetDialog(
    onDismissRequest: () -> Unit,
    title: String?,
    modifier: Modifier = Modifier,
    dismissible: Boolean = true,
    confirmInFooter: Boolean = false,
    confirmAction: (@Composable () -> Unit)? = null,
    dismissAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
)

/**
 * Returns platform-appropriate [SwitchColors] for `AdaptiveSwitch`.
 *
 * On iOS 26+, preserves the native white thumb and translucent neutral unchecked track rather than
 * leaking Material 3's dark `outline` thumb/border (workaround for Nativra/Nativra#186).
 */
@Composable
expect fun passVaultSwitchColors(): SwitchColors

/**
 * Returns platform-appropriate [SliderColors] for `AdaptiveSlider`.
 *
 * On iOS 26+, preserves a crisp white thumb on top of the active accent track rather than tinting
 * the Liquid Glass thumb with Material 3's `primary` (workaround for Nativra/Nativra#186).
 */
@Composable
expect fun passVaultSliderColors(): SliderColors
