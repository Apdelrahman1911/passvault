package com.passvault.core.designsystem.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.passvault.core.designsystem.theme.VaultShapes
import io.github.nativra.ui.ExperimentalNativraUiApi
import io.github.nativra.ui.dropdown.AdaptiveDropDownItem
import io.github.nativra.ui.dropdown.AdaptiveDropDownSection
import io.github.nativra.ui.uikit.UIKitImage

@Composable
fun EditorialTabs(
    labels: List<String>,
    selected: Int,
    tag: (Int) -> String,
    enabled: Boolean = true,
    select: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant),
        shape = CircleShape,
    ) {
        Row(Modifier.fillMaxWidth().selectableGroup().padding(3.dp)) {
            labels.forEachIndexed { index, label ->
                val active = selected == index
                Surface(
                    modifier = Modifier.weight(1f).clip(CircleShape).testTag(tag(index))
                        .selectable(active, enabled, Role.Tab) { select(index) },
                    color = if (active) colors.primaryContainer else Color.Transparent,
                    contentColor = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    shape = CircleShape,
                ) {
                    Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                        Text(
                            label,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun EditorialBadge(text: String, highlighted: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (highlighted) colors.primaryContainer else colors.surfaceContainerHigh,
        contentColor = if (highlighted) colors.onPrimaryContainer else colors.onSurfaceVariant,
    ) {
        Text(text, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@OptIn(ExperimentalNativraUiApi::class)
@Composable
fun <T> EditorialChoice(
    selected: T,
    values: List<T>,
    label: @Composable (T) -> String,
    enabled: Boolean = true,
    change: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val optionLabels = values.map { option -> option to label(option) }
    Box {
        Surface(
            onClick = { expanded = true },
            enabled = enabled && values.isNotEmpty(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label(selected), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = null)
            }
        }
        PassVaultAdaptiveDropDown(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            iosItems = optionLabels.map { (option, title) ->
                AdaptiveDropDownItem(
                    title = title,
                    iosIcon = if (option == selected) UIKitImage.SystemName("checkmark") else null,
                    onClick = {
                        expanded = false
                        change(option)
                    },
                )
            },
        ) {
            optionLabels.forEach { (option, title) ->
                DropdownMenuItem(
                    text = { Text(title) },
                    onClick = {
                        expanded = false
                        change(option)
                    },
                )
            }
        }
    }
}

/**
 * Renders PassVault's dropdown menus using pure Compose Material 3 [DropdownMenu] on every
 * platform.
 *
 * Nativra's iOS `AdaptiveDropDown` hosts a `UIKitView` (`UIContextMenuInteraction` / `UIMenu`)
 * which both punches an opaque cutout over the anchor unless shrunk/unmounted and stalls Compose
 * Multiplatform's `CAMetalLayer` frame presentation after `UIMenu` dismissal until the next UIKit
 * input event (even when kept mounted with `expanded = false` across dismissal). Using Compose's
 * [DropdownMenu] directly guarantees immediate frame redraws, zero cutouts, full Light/Dark/RTL
 * styling, and uniform behavior across Android, iOS, and Desktop.
 */
@OptIn(ExperimentalNativraUiApi::class)
@Suppress("UnusedParameter", "UNUSED_PARAMETER")
@Composable
fun BoxScope.PassVaultAdaptiveDropDown(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    iosItems: List<AdaptiveDropDownItem>,
    modifier: Modifier = Modifier,
    anchorAlignment: Alignment = Alignment.BottomStart,
    iosSections: List<AdaptiveDropDownSection> = emptyList(),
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
