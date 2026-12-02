package com.passvault.desktop.quickaccess

/** Open the normal vault surface so search, clipboard expiry, and focus-loss locking use its existing controls. */
internal class QuickAccessController(
    private val restoreWindow: () -> Unit,
    private val isUnlocked: () -> Boolean,
    private val openSearch: () -> Unit,
) {
    fun open() {
        restoreWindow()
        if (isUnlocked()) openSearch()
    }
}
