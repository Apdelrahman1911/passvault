package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import io.github.nativra.ui.toggle.AdaptiveSwitch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.passVaultSwitchColors
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.item.VaultItemType
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun RevealButton(label: String, visible: Boolean, change: (Boolean) -> Unit) {
    LaunchedEffect(visible) {
        if (visible) {
            delay(15_000)
            change(false)
        }
    }
    IconButton({ change(!visible) }) {
        Icon(
            if (visible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
            stringResource(if (visible) Res.string.ui_hide_value else Res.string.ui_show_value, label),
        )
    }
}

private fun PayloadField.keyboard(type: VaultItemType) = when {
    key in listOf("pin", "cvv") -> KeyboardType.NumberPassword
    key == "number" && type in listOf(VaultItemType.CREDIT_CARD, VaultItemType.DEBIT_CARD) ->
        KeyboardType.NumberPassword
    masked -> KeyboardType.Password
    range != null -> KeyboardType.Number
    key == "endpoint" -> KeyboardType.Uri
    key == "email" -> KeyboardType.Email
    key == "phone" -> KeyboardType.Phone
    else -> KeyboardType.Text
}

private val PayloadField.lines
    get() = when (key) {
        "text" -> 8
        "privateKey", "privatePem", "publicKey", "chainPem", "codes" -> 4
        "address", "classes", "scopes", "urls" -> 2
        else -> 1
    }

@Composable
internal fun TypedInput(
    label: String,
    value: String,
    secret: Boolean,
    lines: Int = 1,
    keyboard: KeyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
    mono: Boolean = secret,
    error: String? = null,
    change: (String) -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    val style = MaterialTheme.typography.bodyLarge
    OutlinedTextField(
        value, change, Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = lines == 1, minLines = lines, maxLines = if (lines == 1) 1 else 12,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = !secret && !mono),
        visualTransformation = if (secret && !visible) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon = if (secret) ({ RevealButton(label, visible) { visible = it } }) else null,
        textStyle = if (mono) style.copy(fontFamily = FontFamily.Monospace) else style,
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        shape = MaterialTheme.shapes.medium,
    )
}

@Composable
internal fun PayloadInputs(type: VaultItemType, fields: List<PayloadField>, changes: MutableMap<String, String>) {
    if (fields.isEmpty()) return
    TypedSection(stringResource(type.section)) {
        val pairs = mapOf("host" to "port", "month" to "year", "cvv" to "pin")
        fields.filterNot { it.key in pairs.values }.forEach { field ->
            key(field.key) {
                val next = fields.find { it.key == pairs[field.key] }
                if (next == null) {
                    FieldInput(type, field, changes)
                } else {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        if (maxWidth < 420.dp) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                FieldInput(type, field, changes)
                                FieldInput(type, next, changes)
                            }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Column(Modifier.weight(if (field.key == "host") 1.6f else 1f)) {
                                    FieldInput(type, field, changes)
                                }
                                Column(Modifier.weight(1f)) { FieldInput(type, next, changes) }
                            }
                        }
                    }
                }
            }
        }
        if (fields.conflictingKeys(changes)) {
            Text(stringResource(Res.string.typed_conflict), color = MaterialTheme.colorScheme.error)
        }
    }
}

internal fun List<PayloadField>.conflictingKeys(changes: Map<String, String>): Boolean =
    count { field ->
        field.key in listOf("hardwareRef", "privateKey", "privatePem") &&
            (changes[field.key] ?: field.value).isNotEmpty()
    } > 1

@Composable
private fun FieldInput(type: VaultItemType, field: PayloadField, changes: MutableMap<String, String>) {
    val value = changes[field.key] ?: field.value
    val change: (String) -> Unit = { changes[field.key] = it }
    val label = when (field.key) {
        "month" -> Res.string.typed_month
        "year" -> Res.string.typed_year
        else -> field.formLabel(type)
    }
    Column(Modifier.testTag("typed.${field.key}")) {
        if (field.key == "hidden") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(label), Modifier.weight(1f))
                AdaptiveSwitch(value.toBoolean(), { change(it.toString()) }, colors = passVaultSwitchColors())
            }
        } else {
            val range = field.range
            val error = if (range != null && !field.valid(value)) {
                stringResource(Res.string.typed_range, range.first, range.last)
            } else null
            TypedInput(
                stringResource(label), value, field.masked, field.lines, field.keyboard(type),
                field.masked || field.key in listOf("chainPem", "publicKey", "routing", "bic"),
                error, change,
            )
            Suggestions(field.key, value, change)
        }
    }
}

@Composable
private fun Suggestions(key: String, value: String, change: (String) -> Unit) {
    val choices = when (key) {
        "security" -> listOf("WPA3", "WPA2", "WPA2/WPA3", "WEP", "Open")
        "engine" -> listOf("PostgreSQL", "MySQL", "SQLite", "MongoDB", "Redis")
        "protocol" -> listOf("SSH", "SFTP", "RDP", "HTTPS")
        else -> return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        choices.forEach { choice ->
            FilterChip(value == choice, { change(choice) }, label = {
                Text(if (choice == "Open") stringResource(Res.string.typed_open) else choice)
            })
        }
    }
}
