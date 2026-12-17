package com.passvault.core.designsystem.platform

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Whether this platform overlays its system bars on the Compose scene. */
expect val drawsBehindSystemBars: Boolean

/** Keeps native system-bar icon contrast aligned with the in-app theme. */
@Composable
expect fun ConfigureSystemBarAppearance(darkTheme: Boolean)

/**
 * Clips scrollable screen content strictly below Scaffold insets and fixed top bars so
 * scrolling headers or fields never collide with the back button, actions, or status bar.
 */
fun Modifier.scaffoldVerticalScroll(
    state: ScrollState,
    paddingValues: PaddingValues,
): Modifier = padding(paddingValues)
    .consumeWindowInsets(paddingValues)
    .verticalScroll(state)

/** Keeps a lazy viewport below system bars and fixed top bars on every platform. */
fun Modifier.scaffoldLazyViewport(paddingValues: PaddingValues): Modifier =
    padding(paddingValues)
        .consumeWindowInsets(paddingValues)

/** Uses an opaque background matching the screen so content never bleeds through top bars. */
@Composable
fun passVaultTopAppBarColors(): TopAppBarColors {
    val containerColor = MaterialTheme.colorScheme.background
    return TopAppBarDefaults.topAppBarColors(
        containerColor = containerColor,
        scrolledContainerColor = containerColor,
    )
}

/** Avoids applying the status-bar inset twice to an app bar inside a Scaffold scroll container. */
@Composable
fun passVaultScrollableTopAppBarInsets(): WindowInsets = WindowInsets(0, 0, 0, 0)
