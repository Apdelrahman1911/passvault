package com.passvault.core.designsystem.components

import androidx.compose.ui.graphics.Color

data class QuickAccessEntry(val id: String, val title: String, val activate: () -> Unit)

data class VaultChoice(val id: String, val name: String, val color: Color, val locked: Boolean)
