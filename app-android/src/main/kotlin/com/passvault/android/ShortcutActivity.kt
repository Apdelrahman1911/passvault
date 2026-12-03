package com.passvault.android

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.passvault.core.navigation.ExternalNavigationDispatcher
import com.passvault.core.navigation.ExternalNavigationSource
import com.passvault.core.navigation.RawExternalNavigationInput
import java.util.UUID
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.domain.repository.lockWithBoundedRetry
import com.passvault.android.widget.WidgetAction
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/** Launcher shortcuts carry only a fixed command. Shared navigation rechecks the active vault session. */
class ShortcutActivity : ComponentActivity() {
    private val vault: VaultRepository by inject()

    private val dispatcher: ExternalNavigationDispatcher by inject()

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        val action = when (intent.action) {
            "com.passvault.android.shortcut.lock" -> WidgetAction.ACTION_LOCK_VAULT
            "com.passvault.android.shortcut.search" -> WidgetAction.ACTION_QUICK_SEARCH
            "com.passvault.android.shortcut.generator" -> WidgetAction.ACTION_QUICK_GENERATOR
            else -> WidgetAction.parse(intent.action, intent.getStringExtra(WidgetAction.EXTRA))
        }
        lifecycleScope.launch {
            try {
                when (action) {
                    null -> Unit
                    WidgetAction.ACTION_LOCK_VAULT -> vault.lockWithBoundedRetry()
                    else -> open(action)
                }
            } finally {
                finish()
            }
        }
    }

    private suspend fun open(action: WidgetAction) {
        action.navigationPath(vault.getSessionState().first())?.let { path ->
            dispatcher.submit(
                RawExternalNavigationInput(
                    UUID.randomUUID().toString(), ExternalNavigationSource.PLATFORM_INTENT, listOf(path),
                ),
            )
        }
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
            ),
        )
    }
}
