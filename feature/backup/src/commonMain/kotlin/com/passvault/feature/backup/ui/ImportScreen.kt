@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.passvault.feature.backup.ui

import androidx.compose.ui.platform.testTag
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.stringResource

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.apdelrahman1911.nativecmpkit.ui.button.AdaptiveIconButton
import com.passvault.feature.backup.presentation.BackupViewModel
import com.passvault.core.designsystem.platform.passVaultTopAppBarColors

@Composable
fun ImportScreen(
    viewModel: BackupViewModel,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = viewModel.state.collectAsState().value
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    AdaptiveIconButton(
                        modifier = Modifier.padding(start = 8.dp).testTag("nav.back"),
                        onClick = onNavigateBack,
                        enabled = !state.hasActiveOperation,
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
        BackupImportContent(
            state = state,
            onEvent = viewModel::onEvent,
            modifier = Modifier,
            contentPadding = padding,
        )
    }
}
