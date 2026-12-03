package com.passvault.core.designsystem.components

import androidx.compose.ui.graphics.Color

data class QuickAccessEntry(val id: String, val title: String, val activate: () -> Unit) {
    override fun toString(): String = "QuickAccessEntry(redacted)"
}

data class VaultChoice(val id: String, val name: String, val color: Color, val locked: Boolean) {
    override fun toString(): String = "VaultChoice(redacted)"
}
