package com.passvault.core.designsystem.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.theme.PassVaultTextStyles
import com.passvault.core.designsystem.theme.VaultElevation
import com.passvault.core.designsystem.theme.VaultShapes
import org.jetbrains.compose.resources.stringResource

/** Reveal and clipboard confirmation state belong to the session-scoped caller. */
@Composable
fun SecretFieldCard(
    label: String,
    revealedValue: String?,
    onToggleReveal: () -> Unit,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier,
    status: String? = null,
    copied: Boolean = false,
    valueModifier: Modifier = Modifier,
    revealModifier: Modifier = Modifier,
    copyModifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier, shape = VaultShapes.Card,
        border = BorderStroke(VaultElevation.hairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelMedium)
                val hiddenDescription = stringResource(Res.string.secure_field_password_hidden)
                val maskedModifier = if (revealedValue == null) {
                    valueModifier.clearAndSetSemantics { contentDescription = hiddenDescription }
                } else {
                    valueModifier
                }
                Text(
                    revealedValue ?: "••••••••",
                    modifier = maskedModifier,
                    style = PassVaultTextStyles.SecureText.copy(textDirection = TextDirection.Ltr),
                )
                if (status != null) Surface(
                    shape = VaultShapes.Chip, color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(status, Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelSmall)
                }
            }
            IconButton(onClick = onToggleReveal, modifier = revealModifier) {
                val hidden = revealedValue == null
                Icon(
                    if (hidden) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                    stringResource(if (hidden) Res.string.ui_show_value else Res.string.ui_hide_value, label),
                )
            }
            IconButton(onClick = onCopy, modifier = copyModifier) {
                Icon(
                    if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                    if (copied) stringResource(Res.string.workspace_copied)
                    else stringResource(Res.string.ui_copy_value, label),
                )
            }
        }
    }
}
