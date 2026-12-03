package com.passvault.core.designsystem.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import java.awt.Toolkit
import java.beans.PropertyChangeListener

@Composable
internal actual fun systemHighContrast(): Boolean {
    val toolkit = remember { Toolkit.getDefaultToolkit() }
    val property = "win.highContrast.on"
    val contrast = remember { mutableStateOf(toolkit.getDesktopProperty(property) == true) }
    DisposableEffect(toolkit) {
        val listener = PropertyChangeListener { contrast.value = it.newValue == true }
        toolkit.addPropertyChangeListener(property, listener)
        contrast.value = toolkit.getDesktopProperty(property) == true
        onDispose { toolkit.removePropertyChangeListener(property, listener) }
    }
    return contrast.value
}
