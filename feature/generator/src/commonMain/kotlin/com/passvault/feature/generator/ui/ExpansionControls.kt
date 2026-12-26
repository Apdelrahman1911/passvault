package com.passvault.feature.generator.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun Action(label: StringResource, enabled: Boolean = true, click: () -> Unit) {
    val borderColor = if (enabled) {
        MaterialTheme.colorScheme.outline
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    OutlinedButton(
        onClick = click,
        enabled = enabled,
        border = BorderStroke(1.dp, borderColor),
    ) { Text(stringResource(label)) }
}
