package com.passvault.core.designsystem.platform

import androidx.compose.ui.Modifier

/**
 * Projects Compose test tags to Android accessibility resource IDs inside
 * standalone dialog windows that do not inherit the root Activity semantics tree.
 */
expect fun Modifier.projectDialogTestTags(): Modifier
