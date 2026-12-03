package com.passvault.core.designsystem.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIAccessibilityDarkerSystemColorsStatusDidChangeNotification
import platform.UIKit.UIAccessibilityDarkerSystemColorsEnabled

@Composable
internal actual fun systemHighContrast(): Boolean {
    val contrast = remember { mutableStateOf(UIAccessibilityDarkerSystemColorsEnabled()) }
    DisposableEffect(Unit) {
        val center = NSNotificationCenter.defaultCenter
        val observer = center.addObserverForName(
            UIAccessibilityDarkerSystemColorsStatusDidChangeNotification,
            null,
            NSOperationQueue.mainQueue,
        ) { contrast.value = UIAccessibilityDarkerSystemColorsEnabled() }
        contrast.value = UIAccessibilityDarkerSystemColorsEnabled()
        onDispose { center.removeObserver(observer) }
    }
    return contrast.value
}
