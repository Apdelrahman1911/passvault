package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.model.MasterPasswordPolicy
import com.passvault.core.domain.model.SensitiveText
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun RotateVaultKeyDialog(rotate: suspend (SensitiveText, SensitiveText) -> Unit, dismiss: () -> Unit) {
    var current by remember { mutableStateOf("") }
    var replacement by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val replacementAccepted = remember(replacement) {
        replacement.isNotEmpty() && MasterPasswordPolicy.accepts(replacement)
    }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(stringResource(Res.string.exp_rotate)) },
        text = {
            Column {
                Text(stringResource(Res.string.exp_reauth))
                SecureTextField(
                    current,
                    { if (!busy) current = it },
                    label = stringResource(Res.string.ui_current_password),
                )
                SecureTextField(
                    replacement,
                    { if (!busy) replacement = it },
                    label = stringResource(Res.string.ui_new_password),
                )
                SecureTextField(
                    confirmation,
                    { if (!busy) confirmation = it },
                    label = stringResource(Res.string.ui_confirm_new_password),
                )
            }
        },
        confirmButton = {
            ItemAction(
                Res.string.exp_rotate,
                !busy && current.isNotEmpty() && replacementAccepted &&
                    replacement == confirmation && replacement != current,
            ) {
                val old = SensitiveText.from(current)
                val new = SensitiveText.from(replacement)
                current = ""
                replacement = ""
                confirmation = ""
                busy = true
                try {
                    require(MasterPasswordPolicy.accepts(new))
                    rotate(old, new)
                    dismiss()
                } finally {
                    busy = false
                    old.clear()
                    new.clear()
                }
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, enabled = !busy) {
                Text(stringResource(Res.string.action_cancel))
            }
        },
    )
}
