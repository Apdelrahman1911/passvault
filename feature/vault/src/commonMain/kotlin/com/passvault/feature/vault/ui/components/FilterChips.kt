package com.passvault.feature.vault.ui.components

import androidx.compose.ui.platform.testTag
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.stringResource

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.passvault.feature.vault.presentation.VaultViewModel
import org.jetbrains.compose.resources.StringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FilterChips(
    activeFilter: VaultViewModel.CredentialFilter,
    onFilterChanged: (VaultViewModel.CredentialFilter) -> Unit,
    modifier: Modifier = Modifier,
    wrap: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    val chips: @Composable () -> Unit = { CredentialFilterChipSet(activeFilter, onFilterChanged) }
    if (wrap) {
        // Narrow side rails wrap chips onto aligned rows instead of hard-clipping them at the rail edge.
        FlowRow(
            modifier = modifier.padding(contentPadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) { chips() }
    } else {
        // Padding lives inside the scroll container so chips scroll edge-to-edge instead of clipping at the inset.
        Row(
            modifier = modifier
                .horizontalScroll(rememberScrollState())
                .padding(contentPadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) { chips() }
    }
}

@Composable
private fun CredentialFilterChipSet(
    activeFilter: VaultViewModel.CredentialFilter,
    onFilterChanged: (VaultViewModel.CredentialFilter) -> Unit,
) {
    CredentialFilterChip(
        modifier = Modifier.testTag("vault.filter.all"),
        option = VaultViewModel.CredentialFilter.ALL,
        activeFilter = activeFilter,
        icon = Icons.AutoMirrored.Filled.List,
        label = Res.string.ui_all,
        onFilterChanged = onFilterChanged,
    )
    CredentialFilterChip(
        modifier = Modifier.testTag("vault.filter.favorites"),
        option = VaultViewModel.CredentialFilter.FAVORITES,
        activeFilter = activeFilter,
        icon = Icons.Default.Favorite,
        label = Res.string.nav_favorites,
        onFilterChanged = onFilterChanged,
    )
    CredentialFilterChip(
        modifier = Modifier.testTag("vault.filter.weak"),
        option = VaultViewModel.CredentialFilter.WEAK_PASSWORDS,
        activeFilter = activeFilter,
        icon = Icons.Default.Warning,
        label = Res.string.password_strength_weak,
        onFilterChanged = onFilterChanged,
    )
    CredentialFilterChip(
        modifier = Modifier.testTag("vault.filter.duplicates"),
        option = VaultViewModel.CredentialFilter.DUPLICATES,
        activeFilter = activeFilter,
        icon = Icons.Default.ContentCopy,
        label = Res.string.ui_duplicates,
        onFilterChanged = onFilterChanged,
    )
    CredentialFilterChip(
        modifier = Modifier.testTag("vault.filter.expired"),
        option = VaultViewModel.CredentialFilter.EXPIRED,
        activeFilter = activeFilter,
        icon = Icons.Default.Schedule,
        label = Res.string.vault_filter_expired,
        onFilterChanged = onFilterChanged,
    )
    CredentialFilterChip(
        modifier = Modifier.testTag("vault.filter.old"),
        option = VaultViewModel.CredentialFilter.OLD_PASSWORDS,
        activeFilter = activeFilter,
        icon = Icons.Default.Schedule,
        label = Res.string.ui_old,
        onFilterChanged = onFilterChanged,
    )
}

@Composable
private fun CredentialFilterChip(
    modifier: Modifier,
    option: VaultViewModel.CredentialFilter,
    activeFilter: VaultViewModel.CredentialFilter,
    icon: ImageVector,
    label: StringResource,
    onFilterChanged: (VaultViewModel.CredentialFilter) -> Unit,
) {
    FilterChip(
        modifier = modifier,
        selected = activeFilter == option,
        onClick = { onFilterChanged(option) },
        label = { Text(stringResource(label)) },
        leadingIcon = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
        },
    )
}
