package com.passvault.shared.platform

internal actual fun loadWorkspaceWidths() = WorkspaceWidths()

@Suppress("UNUSED_PARAMETER")
internal actual fun saveWorkspaceWidths(widths: WorkspaceWidths) = Unit
