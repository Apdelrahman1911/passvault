package com.passvault.shared.expansion

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
    AlertDialog(
        onDismissRequest = { response.complete(null) },
        title = { Text(stringResource(Res.string.exp_reauth)) },
        text = { password.Field(Res.string.ui_master_password) },
        confirmButton = {
            PanelButton(Res.string.exp_confirm, password.text.isNotEmpty()) {
                val submitted = password.take()
                if (!response.complete(submitted)) submitted.clear()
            }
        },
        dismissButton = { PanelButton(Res.string.exp_cancel) { response.complete(null) } },
    )
}
