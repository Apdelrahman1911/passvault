package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.model.MasterPasswordPolicy
import com.passvault.core.domain.model.SensitiveText
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun RotateVaultKeyDialog(rotate: suspend (SensitiveText, SensitiveText) -> Unit, dismiss: () -> Unit) {
    val current = remember { mutableStateOf("") }
    val replacement = remember { mutableStateOf("") }
    val confirmation = remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val replacementAccepted = remember(replacement.value) {
        replacement.value.isNotEmpty() && MasterPasswordPolicy.accepts(replacement.value)
    }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(stringResource(Res.string.exp_rotate)) },
        text = { RotatePasswordFields(current, replacement, confirmation, busy) },
        confirmButton = {
            ItemAction(
                Res.string.exp_rotate,
                !busy && current.value.isNotEmpty() && replacementAccepted &&
                    replacement.value == confirmation.value && replacement.value != current.value,
            ) {
                val old = SensitiveText.from(current.value)
                val new = SensitiveText.from(replacement.value)
                current.value = ""
                replacement.value = ""
                confirmation.value = ""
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

@Composable
private fun RotatePasswordFields(
    current: MutableState<String>,
    replacement: MutableState<String>,
    confirmation: MutableState<String>,
    busy: Boolean,
) {
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(Res.string.exp_reauth))
        SecureTextField(
            current.value,
            { if (!busy) current.value = it },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(Res.string.ui_current_password),
        )
        SecureTextField(
            replacement.value,
            { if (!busy) replacement.value = it },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(Res.string.ui_new_password),
        )
        SecureTextField(
            confirmation.value,
            { if (!busy) confirmation.value = it },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(Res.string.ui_confirm_new_password),
        )
    }
}
