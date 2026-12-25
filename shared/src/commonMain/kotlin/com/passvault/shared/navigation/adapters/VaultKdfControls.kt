package com.passvault.shared.navigation.adapters

import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.VaultKdfConfiguration
import com.passvault.core.security.kdf.Argon2idBenchmarkService
import com.passvault.core.security.kdf.Argon2idProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

private val presets = mapOf(
    Argon2idProfile.INTERACTIVE to Res.string.exp_interactive,
    Argon2idProfile.MODERATE to Res.string.exp_moderate,
    Argon2idProfile.HIGH to Res.string.exp_high,
    Argon2idProfile.PARANOID to Res.string.exp_paranoid,
)

@Composable
internal fun VaultKdfControls() {
    val configuration: VaultKdfConfiguration = koinInject()
    val crypto: CryptoEngine = koinInject()
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<Argon2idProfile?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<StringResource?>(null) }
    var timings by remember { mutableStateOf(emptyMap<Argon2idProfile, Long>()) }

    presets.forEach { (profile, label) ->
        OutlinedButton(
            onClick = { pending = profile },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        ) {
            val name = stringResource(label)
            val result = timings[profile]?.let { stringResource(Res.string.kdf_measurement, name, it) }
            Text(result ?: name, Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
        }
    }
    OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
        busy = true
        status = null
        scope.launch {
            try {
                timings = withContext(Dispatchers.Default) { Argon2idBenchmarkService(crypto).benchmark() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                status = Res.string.kdf_benchmark_error
            } finally {
                busy = false
            }
        }
    }) { Text(stringResource(Res.string.exp_benchmark)) }
    status?.let { Text(stringResource(it)) }
    pending?.let { profile ->
        ConfirmKdfProfile(profile, dismiss = { pending = null }) { password, allowDowngrade ->
            pending = null
            busy = true
            status = null
            scope.launch {
                val secret = SensitiveText.from(password)
                try {
                    configuration.configureKdf(secret, requireNotNull(profile.preset), allowDowngrade).getOrThrow()
                    status = Res.string.kdf_updated
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    status = Res.string.kdf_failed
                } finally {
                    secret.clear()
                    busy = false
                }
            }
        }
    }
}

@Composable
private fun ConfirmKdfProfile(
    profile: Argon2idProfile,
    dismiss: () -> Unit,
    confirm: (String, Boolean) -> Unit,
) {
    var password by remember(profile) { mutableStateOf("") }
    var allowDowngrade by remember(profile) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(presets.getValue(profile))) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SecureTextField(
                    password,
                    { password = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = stringResource(Res.string.ui_master_password),
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(allowDowngrade, role = Role.Checkbox, onValueChange = { allowDowngrade = it }),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(allowDowngrade, onCheckedChange = null)
                    Text(stringResource(Res.string.kdf_allow_downgrade))
                }
            }
        },
        confirmButton = {
            TextButton(enabled = password.isNotEmpty(), onClick = {
                confirm(password, allowDowngrade)
                password = ""
            }) { Text(stringResource(Res.string.exp_confirm)) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(Res.string.exp_cancel)) } },
    )
}
