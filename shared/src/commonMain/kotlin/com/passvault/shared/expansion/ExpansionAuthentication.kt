package com.passvault.shared.expansion

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.passvault.core.designsystem.components.PassVaultAdaptiveSheetDialog
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.model.SensitiveText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.compose.resources.stringResource

internal class ExpansionAuthentication(private val verify: suspend (SensitiveText) -> Boolean) {
    private val mutex = Mutex()
    val pending = MutableStateFlow<CompletableDeferred<SensitiveText?>?>(null)

    suspend fun confirm(): Boolean = mutex.withLock {
        val response = CompletableDeferred<SensitiveText?>()
        pending.value = response
        try {
            response.await()?.let { verify(it) } == true
        } finally {
            pending.value = null
            // Also wipe a password delivered concurrently with cancellation.
            response.complete(null)
            withContext(NonCancellable) { response.await()?.clear() }
        }
    }
}

@Composable
internal fun ExpansionAuthenticationPrompt(authentication: ExpansionAuthentication?) {
    val request by (authentication ?: return).pending.collectAsState()
    val response = request ?: return
    val password = rememberSecretInput()
    PassVaultAdaptiveSheetDialog(
        onDismissRequest = { response.complete(null) },
        title = stringResource(Res.string.ui_confirm_master_password),
        confirmAction = {
            TextButton(
                enabled = password.text.isNotEmpty(),
                onClick = {
                    val submitted = password.take()
                    if (!response.complete(submitted)) submitted.clear()
                },
            ) { Text(stringResource(Res.string.exp_confirm)) }
        },
        dismissAction = {
            TextButton(onClick = { response.complete(null) }) {
                Text(stringResource(Res.string.exp_cancel))
            }
        },
    ) {
        password.Field(Res.string.ui_master_password)
    }
}
