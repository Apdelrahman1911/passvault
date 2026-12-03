package com.passvault.core.designsystem.platform

import androidx.compose.runtime.Composable
import android.app.UiModeManager
import android.content.Context
import android.os.Build
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

@Composable
internal actual fun systemHighContrast(): Boolean {
    if (Build.VERSION.SDK_INT < 34) return false
    val context = LocalContext.current
    val manager = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
    val contrast = remember(manager) { mutableStateOf(manager.contrast) }
    DisposableEffect(manager) {
        val listener = UiModeManager.ContrastChangeListener { contrast.value = it }
        manager.addContrastChangeListener(context.mainExecutor, listener)
        contrast.value = manager.contrast
        onDispose { manager.removeContrastChangeListener(listener) }
    }
    return contrast.value > 0f
}
