package com.passvault.core.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.tokens.ComponentSpacing

/** Geometry shared by the floating navigation dock and the screens that scroll beneath it. */
object NavigationDockMetrics {
    /**
     * Bottom content clearance for scrollable screens shown above the floating dock: the dock pill
     * (48dp actions + 4dp inset) plus its outer margin, home indicator clearance on compact phones,
     * and generous breathing room so the last row can always be scrolled fully clear of the pill.
     */
    val ContentClearance: Dp = 176.dp

    /** Height of the soft background fade that lets content recede behind the dock. */
    val ScrimHeight: Dp = 108.dp

    /** Bottom padding applied to snackbars so they appear cleanly above the floating dock pill. */
    val SnackbarClearance: Dp = 80.dp
}

/**
 * Bottom clearance a scrollable screen must reserve for the floating navigation dock.
 * The authenticated tab shell provides [NavigationDockMetrics.ContentClearance] while the dock is visible;
 * screens outside that shell (onboarding, unlock, dialogs) observe zero.
 */
val LocalNavigationDockClearance = compositionLocalOf { 0.dp }

/** The larger of a screen's own bottom spacing and the floating dock clearance. */
@Composable
@ReadOnlyComposable
fun dockAwareBottomPadding(base: Dp = ComponentSpacing.screenVertical): Dp =
    maxOf(base, LocalNavigationDockClearance.current)

/**
 * SnackbarHost lifted above the floating navigation dock whenever the dock is visible so
 * transient feedback banners never render behind the navigation pill.
 */
@Composable
fun DockAwareSnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
) {
    val bottomPadding = if (LocalNavigationDockClearance.current > 0.dp) {
        NavigationDockMetrics.SnackbarClearance
    } else {
        0.dp
    }
    SnackbarHost(
        hostState = hostState,
        modifier = modifier.padding(bottom = bottomPadding),
    )
}

/**
 * Non-interactive background fade drawn behind the floating dock. It carries no semantics and does not
 * consume pointer input, so scrolled content stays reachable while visually receding beneath the pill.
 */
@Composable
fun NavigationDockScrim(modifier: Modifier = Modifier) {
    val background = MaterialTheme.colorScheme.background
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    0f to background.copy(alpha = 0f),
                    0.45f to background.copy(alpha = 0.85f),
                    0.75f to background,
                    1f to background,
                ),
            )
            .navigationBarsPadding()
            .height(NavigationDockMetrics.ScrimHeight),
    )
}
