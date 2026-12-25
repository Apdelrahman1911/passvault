package com.passvault.feature.settings.ui

import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.TopAppBar
import io.github.nativra.ui.button.AdaptiveIconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.EditorialNavigationGroup
import com.passvault.core.designsystem.components.EditorialNavigationRow
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.ui_go_back
import com.passvault.core.designsystem.platform.passVaultScrollableTopAppBarInsets
import com.passvault.core.designsystem.platform.passVaultTopAppBarColors
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsPinnedTopBar(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        title = {},
        modifier = modifier,
        navigationIcon = {
            AdaptiveIconButton(modifier = Modifier.padding(start = 8.dp).testTag("nav.back"), onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(Res.string.ui_go_back),
                )
            }
        },
        actions = actions,
        colors = passVaultTopAppBarColors(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScrollableTopBar(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        title = {},
        modifier = modifier,
        windowInsets = passVaultScrollableTopAppBarInsets(),
        navigationIcon = {
            AdaptiveIconButton(modifier = Modifier.padding(start = 4.dp).testTag("nav.back"), onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(Res.string.ui_go_back),
                )
            }
        },
        actions = actions,
        colors = passVaultTopAppBarColors(),
    )
}

@Composable
internal fun SettingsSection(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    EditorialNavigationGroup(modifier = modifier, title = title, content = content)
}

/**
 * Settings destination row: icon badge, title, supporting text and a trailing chevron (or custom trailing
 * content). Renders as exactly one Button-role clickable so the row label stays unambiguous for automation.
 */
@Composable
internal fun SettingsItem(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: @Composable (() -> Unit)? = null,
) {
    EditorialNavigationRow(
        icon = icon,
        title = title,
        subtitle = subtitle,
        onClick = onClick,
        modifier = modifier,
        trailing = trailing,
    )
}
