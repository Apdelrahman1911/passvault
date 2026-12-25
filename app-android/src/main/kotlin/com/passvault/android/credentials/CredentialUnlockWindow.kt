package com.passvault.android.credentials

import android.app.Activity
import android.content.Context
import androidx.annotation.RequiresApi
import com.passvault.android.R
import com.passvault.android.autofill.promptVaultPassword
import com.passvault.android.lifecycle.AndroidScreenOffObserver
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.domain.repository.lockWithBoundedRetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Owns only sessions unlocked by Credential Manager for the framework's follow-up selection. */
@RequiresApi(34)
internal class CredentialUnlockWindow(
    context: Context,
    private val vault: VaultRepository,
    private val scope: CoroutineScope,
    private val ensureVaultReady: suspend () -> Boolean = { true },
) {
    private val observer = AndroidScreenOffObserver(context)
    private val mutex = Mutex()
    private var generation: String? = null
    private var timeoutJob: Job? = null

    suspend fun unlock(activity: Activity): String? {
        val secret = if (ensureVaultReady()) {
            promptVaultPassword(activity, activity.getString(R.string.provider_unlock))
        } else {
            null
        } ?: return null
        return try {
            mutex.withLock {
                timeoutJob?.cancel()
                timeoutJob = null
                observer.stop()
                val session = vault.unlock(secret).getOrThrow().value
                generation = session
                if (!observer.start { scope.launch { end(session) } }) {
                    revoke()
                    null
                } else {
                    timeoutJob = scope.launch { delay(30_000); end(session) }
                    session
                }
            }
        } finally {
            secret.clear()
        }
    }

    suspend fun end(session: String) = withContext(NonCancellable) {
        mutex.withLock { if (generation == session) revoke() }
    }

    private suspend fun revoke() {
        timeoutJob?.cancel()
        timeoutJob = null
        val state = vault.getSessionState().first() as? VaultSessionState.Unlocked
        if (state != null && state.sessionId.value == generation) vault.lockWithBoundedRetry()
        generation = null
        observer.stop()
    }
}
