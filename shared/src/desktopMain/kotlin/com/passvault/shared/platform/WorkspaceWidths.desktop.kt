package com.passvault.shared.platform

import java.util.prefs.Preferences

private const val WORKSPACE_NODE = "com/passvault/workspace"
private const val SPLIT_WIDTHS = "vaultSplitWidths"

private val workspacePreferences by lazy { Preferences.userRoot().node(WORKSPACE_NODE) }

internal actual fun loadWorkspaceWidths(): WorkspaceWidths = runCatching {
    val widths = workspacePreferences.get(SPLIT_WIDTHS, "").split(',')
    WorkspaceWidths(
        widths.getOrNull(0)?.toFloatOrNull() ?: 240f,
        widths.getOrNull(1)?.toFloatOrNull() ?: 340f,
    ).sanitized()
}.getOrDefault(WorkspaceWidths())

internal actual fun saveWorkspaceWidths(widths: WorkspaceWidths) {
    runCatching {
        val clean = widths.sanitized()
        workspacePreferences.put(SPLIT_WIDTHS, "${clean.rail},${clean.items}")
    }
}
