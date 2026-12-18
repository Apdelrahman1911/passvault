package com.passvault.feature.generator.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import io.github.apdelrahman1911.nativecmpkit.ui.progress.AdaptiveCircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.theme.editorialSurface
import com.passvault.core.designsystem.theme.onEditorialSurface
import org.jetbrains.compose.resources.stringResource

@Composable
fun PasswordDisplay(
    password: String,
    isGenerating: Boolean,
    onCopy: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showPassword by remember { mutableStateOf(false) }
    LaunchedEffect(password) {
        showPassword = false
    }
    LaunchedEffect(showPassword) {
        if (showPassword) {
            kotlinx.coroutines.delay(15_000)
            showPassword = false
        }
    }

    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.editorialSurface,
        contentColor = MaterialTheme.colorScheme.onEditorialSurface,
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            PasswordValue(
                password = password,
                visible = showPassword,
                isGenerating = isGenerating,
            )
            Spacer(modifier = Modifier.height(16.dp))
            PasswordActions(
                passwordAvailable = password.isNotEmpty(),
                passwordVisible = showPassword,
                isGenerating = isGenerating,
                onCopy = onCopy,
                onVisibilityChange = { showPassword = !showPassword },
                onRefresh = onRefresh,
            )
        }
    }
}

@Composable
private fun PasswordValue(
    password: String,
    visible: Boolean,
    isGenerating: Boolean,
) {
    val hiddenDescription = stringResource(Res.string.secure_field_password_hidden)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (isGenerating) {
            AdaptiveCircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                color = MaterialTheme.colorScheme.onEditorialSurface,
                strokeWidth = 2.dp,
            )
        } else {
            val baseStyle = if (visible && password.length > 32) {
                MaterialTheme.typography.titleMedium
            } else {
                MaterialTheme.typography.headlineSmall
            }
            Text(
                text = when {
                    visible -> password
                    password.isEmpty() -> ""
                    else -> "\u2022".repeat(12)
                },
                style = baseStyle.copy(
                    fontFamily = FontFamily.Monospace,
                    textDirection = TextDirection.Ltr,
                ),
                color = MaterialTheme.colorScheme.onEditorialSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("generator.output")
                    .fillMaxWidth()
                    .then(
                        if (visible || password.isEmpty()) {
                            Modifier
                        } else {
                            Modifier.clearAndSetSemantics { contentDescription = hiddenDescription }
                        },
                    ),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PasswordActions(
    passwordAvailable: Boolean,
    passwordVisible: Boolean,
    isGenerating: Boolean,
    onCopy: () -> Unit,
    onVisibilityChange: () -> Unit,
    onRefresh: () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        maxItemsInEachRow = 2,
    ) {
        PasswordActionButton(
            onClick = onCopy,
            enabled = passwordAvailable,
            icon = Icons.Default.ContentCopy,
            label = stringResource(Res.string.action_copy),
            modifier = Modifier.testTag("generator.copy").weight(1f),
        )
        PasswordActionButton(
            onClick = onVisibilityChange,
            enabled = passwordAvailable,
            icon = if (passwordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
            label = stringResource(if (passwordVisible) Res.string.action_hide else Res.string.action_show),
            modifier = Modifier.testTag("generator.reveal").weight(1f),
        )
        FilledTonalButton(
            onClick = onRefresh,
            enabled = !isGenerating,
            modifier = Modifier.testTag("generator.regenerate").fillMaxWidth(),
        ) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(Res.string.ui_new))
        }
    }
}

@Composable
private fun PasswordActionButton(
    onClick: () -> Unit,
    enabled: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    modifier: Modifier,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        modifier = modifier,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
