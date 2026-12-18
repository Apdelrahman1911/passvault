@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.passvault.feature.backup.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.ui.unit.dp
import io.github.apdelrahman1911.nativecmpkit.ui.button.AdaptiveIconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.passvault.core.designsystem.components.EditorialTabs
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.platform.passVaultTopAppBarColors
import com.passvault.feature.backup.presentation.BackupViewModel
import org.jetbrains.compose.resources.stringResource

@Composable
fun BackupScreen(
    state: BackupViewModel.BackupState,
    onEvent: (BackupViewModel.BackupEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    AdaptiveIconButton(
                        modifier = Modifier.padding(start = 8.dp).testTag("nav.back"),
                        enabled = !state.hasActiveOperation,
                        onClick = { onEvent(BackupViewModel.BackupEvent.OnBackClick) },
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(Res.string.action_back),
                        )
                    }
                },
                colors = passVaultTopAppBarColors(),
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        val tabs: @Composable () -> Unit = {
            EditorialTabs(
                labels = listOf(
                    stringResource(Res.string.ui_create_backup),
                    stringResource(Res.string.ui_restore_backup),
                ),
                selected = state.selectedTab.ordinal,
                tag = { "backup.${BackupViewModel.BackupTab.entries[it].name.lowercase()}" },
                enabled = !state.hasActiveOperation && !state.showRestoreConfirmation,
            ) { index ->
                onEvent(BackupViewModel.BackupEvent.OnTabChanged(BackupViewModel.BackupTab.entries[index]))
            }
        }
        when (state.selectedTab) {
            BackupViewModel.BackupTab.EXPORT ->
                BackupExportContent(state, onEvent, Modifier.padding(padding), tabs = tabs)
            BackupViewModel.BackupTab.IMPORT ->
                BackupImportContent(state, onEvent, Modifier.padding(padding), tabs = tabs)
        }
    }
}
