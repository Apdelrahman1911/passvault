package com.passvault.shared.platform

internal data class WorkspaceWidths(val rail: Float = 240f, val items: Float = 340f) {
    fun sanitized() = WorkspaceWidths(
        rail.takeIf { it.isFinite() && it > 0 } ?: 240f,
        items.takeIf { it.isFinite() && it > 0 } ?: 340f,
    )
}

internal expect fun loadWorkspaceWidths(): WorkspaceWidths

internal expect fun saveWorkspaceWidths(widths: WorkspaceWidths)
