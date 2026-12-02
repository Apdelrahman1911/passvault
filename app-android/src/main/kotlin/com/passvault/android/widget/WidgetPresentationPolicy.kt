package com.passvault.android.widget

import com.passvault.core.domain.model.VaultSessionState

/** The launcher receives only one bit of session state. */
internal enum class WidgetPresentationPolicy {
    LOCKED, UNLOCKED;

    companion object {
        fun fromSession(state: VaultSessionState) = when (state) {
            is VaultSessionState.Unlocked -> UNLOCKED
            else -> LOCKED
        }
    }
}

internal enum class WidgetAction(val wireName: String) {
    ACTION_QUICK_SEARCH("com.passvault.widget.SEARCH"),
    ACTION_QUICK_GENERATOR("com.passvault.widget.GENERATOR"),
    ACTION_LOCK_VAULT("com.passvault.widget.LOCK");

    companion object {
        const val EXTRA = "com.passvault.widget.ACTION"

        fun parse(action: String?, extra: String?): WidgetAction? =
            entries.firstOrNull { it.wireName == action && it.wireName == extra }
    }
}
