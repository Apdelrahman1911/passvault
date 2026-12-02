package com.passvault.core.designsystem.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.tokens.Breakpoints

@Composable
fun AdaptiveVaultWorkspace(
    rail: @Composable () -> Unit,
    items: @Composable () -> Unit,
    inspector: @Composable () -> Unit,
    mobile: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    inspecting: Boolean = false,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val expanded = maxWidth >= Breakpoints.expandedMin
        if (maxWidth < Breakpoints.mediumMin) {
            if (inspecting) inspector() else mobile()
        } else {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.width(240.dp)) { rail() }
                if (expanded) {
                    Box(Modifier.width(340.dp)) { items() }
                    Box(Modifier.weight(1f)) { inspector() }
                } else {
                    Box(Modifier.weight(1f)) { if (inspecting) inspector() else items() }
                }
            }
        }
    }
}
