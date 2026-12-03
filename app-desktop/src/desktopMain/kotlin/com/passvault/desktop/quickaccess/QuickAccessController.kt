package com.passvault.desktop.quickaccess

import com.passvault.core.domain.model.VaultSessionState
import javax.swing.Timer

/** Confined to the AWT event thread. A denied activation expires without opening a palette later. */
internal class QuickAccessController(
    private val restoreWindow: () -> Unit,
    private val session: () -> VaultSessionState.Unlocked?,
    private val focused: () -> Boolean,
    private val openSearch: () -> Unit,
) {
    private var pending: Timer? = null

    fun open() {
        cancel()
        val original = session()
        restoreWindow()
        if (original == null || session() != original) return
        if (focused()) {
            openSearch()
            return
        }
        val start = System.nanoTime()
        pending = Timer(40) { event ->
            if (event.source !== pending) return@Timer
            when {
                session() != original || System.nanoTime() - start >= 1_000_000_000L -> cancel()
                focused() -> {
                    cancel()
                    openSearch()
                }
            }
        }.also { it.start() }
    }

    fun cancel() {
        pending?.stop()
        pending = null
    }
}
