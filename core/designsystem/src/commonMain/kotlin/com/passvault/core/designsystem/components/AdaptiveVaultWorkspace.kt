package com.passvault.core.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.tokens.Breakpoints
import org.jetbrains.compose.resources.stringResource

private val dividerWidth = 12.dp

@Composable
fun AdaptiveVaultWorkspace(
    rail: @Composable () -> Unit,
    items: @Composable () -> Unit,
    inspector: @Composable () -> Unit,
    mobile: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    inspecting: Boolean = false,
    initialRailWidth: Dp = 240.dp,
    initialItemsWidth: Dp = 340.dp,
    onSplitWidthsChanged: (rail: Dp, items: Dp) -> Unit = { _, _ -> },
) {
    var railWidth by remember(initialRailWidth) { mutableStateOf(initialRailWidth) }
    var itemsWidth by remember(initialItemsWidth) { mutableStateOf(initialItemsWidth) }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        when {
            maxWidth < Breakpoints.mediumMin * scale -> if (inspecting) inspector() else mobile()
            maxWidth < Breakpoints.expandedMin * scale -> Row(Modifier.fillMaxSize()) {
                Box(Modifier.width(240.dp * scale)) { rail() }
                Box(Modifier.weight(1f)) { if (inspecting) inspector() else items() }
            }
            else -> ExpandedWorkspace(
                available = maxWidth,
                scale = scale,
                railWidth = railWidth,
                itemsWidth = itemsWidth,
                onResize = { newRail, newItems, finished ->
                    railWidth = newRail
                    itemsWidth = newItems
                    if (finished) onSplitWidthsChanged(newRail, newItems)
                },
                rail = rail,
                items = items,
                inspector = inspector,
            )
        }
    }
}

@Suppress("LongParameterList") // Layout slots and their shared bounds belong to the expanded workspace.
@Composable
private fun ExpandedWorkspace(
    available: Dp,
    scale: Float,
    railWidth: Dp,
    itemsWidth: Dp,
    onResize: (Dp, Dp, Boolean) -> Unit,
    rail: @Composable () -> Unit,
    items: @Composable () -> Unit,
    inspector: @Composable () -> Unit,
) {
    val minimumRail = 200.dp * scale
    val minimumItems = 280.dp * scale
    val splitSpace = available - dividerWidth * 2 - 360.dp * scale
    val railSize = railWidth.coerceIn(minimumRail, splitSpace - minimumItems)
    val itemsSize = itemsWidth.coerceIn(minimumItems, splitSpace - railSize)
    Row(Modifier.fillMaxSize()) {
        Box(Modifier.width(railSize)) { rail() }
        SplitDivider(
            stringResource(Res.string.workspace_resize_rail),
            railSize, minimumRail, splitSpace - itemsSize,
        ) { size, finished -> onResize(size, itemsSize, finished) }
        Box(Modifier.width(itemsSize)) { items() }
        SplitDivider(
            stringResource(Res.string.workspace_resize_items),
            itemsSize, minimumItems, splitSpace - railSize,
        ) { size, finished -> onResize(railSize, size, finished) }
        Box(Modifier.weight(1f)) { inspector() }
    }
}

@Composable
private fun SplitDivider(
    label: String,
    width: Dp,
    minimum: Dp,
    maximum: Dp,
    resize: (Dp, Boolean) -> Unit,
) {
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var focused by remember { mutableStateOf(false) }
    var dragWidth by remember { mutableStateOf<Dp?>(null) }
    val drag = rememberDraggableState { pixels ->
        val delta = with(density) { pixels.toDp() }
        val next = ((dragWidth ?: width) + delta).coerceIn(minimum, maximum)
        dragWidth = next
        resize(next, false)
    }
    Box(
        Modifier.width(dividerWidth).fillMaxHeight()
            .draggable(
                drag, Orientation.Horizontal, reverseDirection = rtl,
                onDragStarted = { dragWidth = width },
                onDragStopped = {
                    dragWidth?.let { resize(it.coerceIn(minimum, maximum), true) }
                    dragWidth = null
                },
            )
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent {
                if (it.type != KeyEventType.KeyDown) return@onKeyEvent false
                val step = when (it.key) {
                    Key.DirectionLeft -> if (rtl) 16.dp else (-16).dp
                    Key.DirectionRight -> if (rtl) (-16).dp else 16.dp
                    else -> return@onKeyEvent false
                }
                resize((width + step).coerceIn(minimum, maximum), true)
                true
            }
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(width.value, minimum.value..maximum.value)
                setProgress { requested ->
                    if (requested.isFinite()) {
                        resize(requested.dp.coerceIn(minimum, maximum), true)
                        true
                    } else false
                }
            }
            .focusable(),
        contentAlignment = Alignment.Center,
    ) {
        val color = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        Box(Modifier.width(if (focused) 3.dp else 1.dp).fillMaxHeight().background(color))
    }
}
