package com.passvault.android

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.domain.repository.lockWithBoundedRetry
import com.passvault.core.navigation.AppCommand
import com.passvault.core.navigation.AppCommandDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/** Launcher shortcuts carry only a fixed command. Shared navigation rechecks the active vault session. */
class ShortcutActivity : ComponentActivity() {
    private val vault: VaultRepository by inject()
    private val dispatcher: AppCommandDispatcher by inject()

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            when (intent.action) {
                "com.passvault.android.shortcut.lock" -> vault.lockWithBoundedRetry()
                "com.passvault.android.shortcut.search" -> open(AppCommand.SEARCH)
                "com.passvault.android.shortcut.generator" -> open(AppCommand.GENERATOR)
            }
            finish()
        }
    }

    private suspend fun open(command: AppCommand) {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        if (vault.getSessionState().first() is VaultSessionState.Unlocked) dispatcher.dispatch(command)
    }
}
