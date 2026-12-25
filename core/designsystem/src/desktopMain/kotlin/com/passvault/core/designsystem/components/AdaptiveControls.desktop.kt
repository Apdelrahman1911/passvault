package com.passvault.core.designsystem.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.platform.projectDialogTestTags
import com.passvault.core.designsystem.theme.VaultShapes
import io.github.nativra.ui.ExperimentalNativraUiApi
import io.github.nativra.ui.datepicker.AdaptiveCompactDatePicker
import io.github.nativra.ui.datepicker.rememberAdaptiveDatePickerState
import io.github.nativra.ui.dropdown.AdaptiveDropDownItem
import io.github.nativra.ui.dropdown.AdaptiveDropDownSection

@OptIn(ExperimentalNativraUiApi::class)
@Suppress("LongParameterList", "UnusedParameter", "UNUSED_PARAMETER")
@Composable
actual fun BoxScope.PassVaultAdaptiveDropDown(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    iosItems: List<AdaptiveDropDownItem>,
    modifier: Modifier,
    anchorAlignment: Alignment,
    iosSections: List<AdaptiveDropDownSection>,
    materialContent: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        shape = VaultShapes.Menu,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        content = materialContent,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongParameterList")
@Composable
actual fun PassVaultCompactDatePicker(
    selectedDateMillis: Long,
    onDateSelected: (Long) -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    placeholder: String,
    confirmText: String,
    dismissText: String,
) {
    val pickerState = rememberAdaptiveDatePickerState(initialSelectedDateMillis = selectedDateMillis)
    LaunchedEffect(selectedDateMillis) {
        if (pickerState.selectedDateMillis != selectedDateMillis) {
            pickerState.selectedDateMillis = selectedDateMillis
        }
    }
    LaunchedEffect(pickerState.selectedDateMillis) {
        val picked = pickerState.selectedDateMillis ?: return@LaunchedEffect
        if (picked != selectedDateMillis) {
            onDateSelected(picked)
        }
    }
    AdaptiveCompactDatePicker(
        state = pickerState,
        modifier = modifier,
        enabled = enabled,
        materialPlaceholder = placeholder,
        materialConfirmText = confirmText,
        materialDismissText = dismissText,
    )
}

@Suppress("LongParameterList", "UnusedParameter", "UNUSED_PARAMETER")
@Composable
actual fun PassVaultAdaptiveSheetDialog(
    onDismissRequest: () -> Unit,
    title: String?,
    modifier: Modifier,
    dismissible: Boolean,
    confirmInFooter: Boolean,
    confirmAction: (@Composable () -> Unit)?,
    dismissAction: (@Composable () -> Unit)?,
    content: @Composable ColumnScope.() -> Unit,
) {
    AlertDialog(
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 16.dp)
            .projectDialogTestTags()
            .then(modifier),
        onDismissRequest = { if (dismissible) onDismissRequest() },
        title = title?.let { label -> { Text(label) } },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                content = content,
            )
        },
        confirmButton = { confirmAction?.invoke() },
        dismissButton = dismissAction,
    )
}

@Composable
actual fun passVaultSwitchColors(): SwitchColors = SwitchDefaults.colors()

@Composable
actual fun passVaultSliderColors(): SliderColors = SliderDefaults.colors()
