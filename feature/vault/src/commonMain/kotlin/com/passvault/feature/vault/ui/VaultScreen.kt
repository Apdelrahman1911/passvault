package com.passvault.feature.vault.ui

import com.passvault.core.designsystem.theme.onEditorialSurface
import com.passvault.core.designsystem.theme.editorialSurface
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import io.github.nativra.ui.button.AdaptiveButton
import io.github.nativra.ui.button.AdaptiveIconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.QuickAccessEntry
import com.passvault.core.designsystem.components.QuickAccessPalette
import com.passvault.core.designsystem.components.EditorialPageHeader
import com.passvault.core.designsystem.components.EditorialStatusBanner
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.text.resolve
import com.passvault.core.designsystem.tokens.Breakpoints
import com.passvault.core.designsystem.tokens.ComponentSpacing
import com.passvault.core.designsystem.tokens.Spacing
import com.passvault.feature.vault.presentation.VaultViewModel
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
fun VaultScreen(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
    showActionDock: Boolean = true,
    modifier: Modifier = Modifier,
) {
    if (state.quickAccessOpen) VaultPalette(state, onEvent)
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val compact = maxWidth < Breakpoints.mediumMin * scale
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                if (compact && showActionDock) {
                    VaultActionDock(
                        onAddClick = {
                            onEvent(VaultViewModel.VaultEvent.OnAddCredentialClick)
                        },
                        onGeneratorClick = {
                            onEvent(VaultViewModel.VaultEvent.OnGeneratorClick)
                        },
                        onTwoFactorCodesClick = {
                            onEvent(VaultViewModel.VaultEvent.OnTwoFactorCodesClick)
                        },
                        onSettingsClick = {
                            onEvent(VaultViewModel.VaultEvent.OnSettingsClick)
                        },
                    )
                }
            },
        ) { padding ->
            VaultScreenContent(
                state = state,
                compact = compact,
                onEvent = onEvent,
                modifier = Modifier.padding(padding).imePadding(),
            )
        }
    }
}

@Composable
private fun VaultPalette(state: VaultViewModel.VaultState, onEvent: (VaultViewModel.VaultEvent) -> Unit) {
    val commands = listOf(
        Res.string.ui_add_credential to VaultViewModel.VaultEvent.OnAddCredentialClick,
        Res.string.ui_lock_vault to VaultViewModel.VaultEvent.OnLockClick,
        Res.string.action_settings to VaultViewModel.VaultEvent.OnSettingsClick,
    ).mapIndexed { index, (label, event) ->
        QuickAccessEntry("command:$index", stringResource(label)) { onEvent(event) }
    }
    val items = state.credentials.map { item ->
        QuickAccessEntry("item:${item.id.value}", item.title) {
            onEvent(VaultViewModel.VaultEvent.OnCredentialClick(item.id))
        }
    }
    QuickAccessPalette(commands + items) { onEvent(VaultViewModel.VaultEvent.QuickAccess(false)) }
}

@Composable
private fun VaultScreenContent(
    state: VaultViewModel.VaultState,
    compact: Boolean,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
    modifier: Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        VaultHeaderContainer(state, compact, onEvent)
        VaultErrorBanner(state, onEvent)
        CredentialListContainer(state, onEvent)
    }
}

@Composable
private fun VaultHeaderContainer(
    state: VaultViewModel.VaultState,
    compact: Boolean,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = ComponentSpacing.screenHorizontal,
                end = ComponentSpacing.screenHorizontal,
                top = if (compact) Spacing.sm else ComponentSpacing.screenVertical,
                bottom = if (compact) Spacing.xs else Spacing.sm,
            ),
        contentAlignment = Alignment.TopCenter,
    ) {
        VaultHeader(
            state = state,
            compact = compact,
            onEvent = onEvent,
            modifier = Modifier
                .widthIn(max = ComponentSpacing.contentMaxWidth)
                .fillMaxWidth(),
        )
    }
}

@Composable
private fun ColumnScope.VaultErrorBanner(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
) {
    val error = state.errorMessage ?: return
    EditorialStatusBanner(
        icon = Icons.Default.Warning,
        title = stringResource(Res.string.ui_passvault),
        message = error.resolve(),
        modifier = Modifier
            .padding(
                horizontal = ComponentSpacing.screenHorizontal,
                vertical = Spacing.sm,
            )
            .widthIn(max = 760.dp)
            .align(Alignment.CenterHorizontally),
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        action = {
            VaultErrorAction(
                canRetry = state.canRetryLoad,
                onEvent = onEvent,
            )
        },
    )
}

@Composable
private fun VaultErrorAction(
    canRetry: Boolean,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
) {
    TextButton(
        onClick = {
            onEvent(
                if (canRetry) {
                    VaultViewModel.VaultEvent.OnRefresh
                } else {
                    VaultViewModel.VaultEvent.OnDismissError
                },
            )
        },
        colors = ButtonDefaults.textButtonColors(
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Text(
            stringResource(
                if (canRetry) Res.string.action_retry else Res.string.ui_dismiss,
            ),
        )
    }
}

@Composable
private fun ColumnScope.CredentialListContainer(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
        contentAlignment = Alignment.TopCenter,
    ) {
        CredentialListScreen(
            state = state,
            onEvent = onEvent,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun VaultHeader(
    state: VaultViewModel.VaultState,
    compact: Boolean,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (compact && state.isSearchActive) {
        VaultSearchHeader(
            query = state.searchQuery,
            onQueryChanged = {
                onEvent(VaultViewModel.VaultEvent.OnSearchQueryChanged(it))
            },
            onDismiss = { onEvent(VaultViewModel.VaultEvent.OnSearchDismiss) },
            modifier = modifier,
        )
    } else if (compact) {
        CompactVaultHeader(onEvent, modifier)
    } else {
        VaultEditorialHeader(state, onEvent, modifier)
    }
}

@Composable
private fun CompactVaultHeader(onEvent: (VaultViewModel.VaultEvent) -> Unit, modifier: Modifier) {
    Row(
        modifier, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        VaultSearchLauncher(
            onClick = { onEvent(VaultViewModel.VaultEvent.OnSearchClick) },
            modifier = Modifier.weight(1f),
        )
        HeaderAction(
            modifier = Modifier.testTag("nav.lock"), icon = Icons.Default.Lock,
            contentDescription = stringResource(Res.string.ui_lock_vault),
            onClick = { onEvent(VaultViewModel.VaultEvent.OnLockClick) },
        )
    }
}

/**
 * Field-shaped search entry point shared by phone and desktop layouts: a single Button-role node labelled
 * "Search credentials" with a leading search glyph and start-aligned placeholder text.
 */
@Composable
internal fun VaultSearchLauncher(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        modifier = modifier
            .heightIn(min = ComponentSpacing.touchTargetMin)
            .testTag("vault.searchOpen")
            .semantics { role = Role.Button },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            Modifier.padding(horizontal = Spacing.md, vertical = Spacing.smMd),
            horizontalArrangement = Arrangement.spacedBy(Spacing.smMd),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(
                stringResource(Res.string.ui_search_credentials),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun VaultSearchHeader(
    query: String,
    onQueryChanged: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier,
) {
    val searchLabel = stringResource(Res.string.ui_search_credentials)
    val focusManager = LocalFocusManager.current
    TextField(
        value = query,
        onValueChange = onQueryChanged,
        placeholder = { Text(searchLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            AdaptiveIconButton(modifier = Modifier.testTag("vault.searchClose"), onClick = onDismiss) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(Res.string.ui_close_search),
                )
            }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
        shape = MaterialTheme.shapes.extraLarge,
        modifier = modifier
            .testTag("vault.query")
            .semantics { contentDescription = searchLabel },
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
            unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
        ),
    )
}

@Composable
private fun VaultEditorialHeader(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
    modifier: Modifier,
) {
    EditorialPageHeader(
        eyebrow = stringResource(Res.string.ui_encrypted_vault),
        title = stringResource(Res.string.ui_passvault),
        subtitle = pluralStringResource(
            Res.plurals.ui_credential_count,
            state.credentialCount,
            state.credentialCount,
        ),
        modifier = modifier,
        actions = { VaultHeaderActions(onEvent) },
    )
}

@Composable
private fun VaultHeaderActions(
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
) {
    HeaderAction(
        modifier = Modifier.testTag("nav.generator"),
        icon = Icons.Default.Password,
        contentDescription = stringResource(Res.string.ui_password_generator),
        onClick = { onEvent(VaultViewModel.VaultEvent.OnGeneratorClick) },
    )
    HeaderAction(
        modifier = Modifier.testTag("nav.twoFactor"),
        icon = Icons.Default.Key,
        contentDescription = stringResource(Res.string.ui_two_factor_codes),
        onClick = { onEvent(VaultViewModel.VaultEvent.OnTwoFactorCodesClick) },
    )
    HeaderAction(
        modifier = Modifier.testTag("nav.settings"),
        icon = Icons.Default.Settings,
        contentDescription = stringResource(Res.string.action_settings),
        onClick = { onEvent(VaultViewModel.VaultEvent.OnSettingsClick) },
    )
    AdaptiveButton(
        onClick = { onEvent(VaultViewModel.VaultEvent.OnAddCredentialClick) },
        modifier = Modifier.testTag("vault.create").heightIn(min = 48.dp),
    ) {
        Icon(Icons.Default.Add, contentDescription = null)
        Text(
            stringResource(Res.string.ui_add_credential),
            modifier = Modifier.padding(start = Spacing.sm),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    HeaderAction(
        modifier = Modifier.testTag("nav.lock"),
        icon = Icons.Default.Lock,
        contentDescription = stringResource(Res.string.ui_lock_vault),
        onClick = { onEvent(VaultViewModel.VaultEvent.OnLockClick) },
    )
}

@Composable
private fun HeaderAction(
    modifier: Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        AdaptiveIconButton(modifier = modifier, onClick = onClick) {
            Icon(icon, contentDescription = contentDescription)
        }
    }
}

@Composable
fun VaultActionDock(
    onAddClick: () -> Unit,
    onGeneratorClick: () -> Unit,
    onTwoFactorCodesClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onHomeClick: () -> Unit = {},
    homeSelected: Boolean = true,
    generatorSelected: Boolean = false,
    twoFactorCodesSelected: Boolean = false,
    settingsSelected: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.editorialSurface,
            contentColor = MaterialTheme.colorScheme.onEditorialSurface,
            shape = CircleShape,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 3.dp,
        ) {
            Row(
                modifier = Modifier.padding(Spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DockAction(
                    modifier = Modifier.testTag("nav.vault"),
                    icon = Icons.Default.Home,
                    contentDescription = stringResource(Res.string.ui_home),
                    selected = homeSelected,
                    onClick = onHomeClick,
                )
                DockAction(
                    modifier = Modifier.testTag("nav.generator"),
                    icon = Icons.Default.Password,
                    contentDescription = stringResource(Res.string.ui_password_generator),
                    selected = generatorSelected,
                    onClick = onGeneratorClick,
                )
                DockAddAction(onClick = onAddClick)
                DockAction(
                    modifier = Modifier.testTag("nav.twoFactor"),
                    icon = Icons.Default.Key,
                    contentDescription = stringResource(Res.string.ui_two_factor_codes),
                    selected = twoFactorCodesSelected,
                    onClick = onTwoFactorCodesClick,
                )
                DockAction(
                    modifier = Modifier.testTag("nav.settings"),
                    icon = Icons.Default.Settings,
                    contentDescription = stringResource(Res.string.action_settings),
                    selected = settingsSelected,
                    onClick = onSettingsClick,
                )
            }
        }
    }
}

@Composable
private fun DockAddAction(onClick: () -> Unit) {
    androidx.compose.material3.FloatingActionButton(
        onClick = onClick,
        modifier = Modifier.testTag("vault.create").size(ComponentSpacing.touchTargetMin),
        shape = CircleShape,
        containerColor = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                Icons.Default.Add,
                contentDescription = stringResource(Res.string.ui_add_credential),
            )
        }
    }
}

@Composable
private fun DockAction(
    modifier: Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = modifier
            .size(ComponentSpacing.touchTargetMin)
            .selectable(
                selected = selected,
                role = Role.Tab,
                onClick = onClick,
            ),
        shape = CircleShape,
        color = if (selected) {
            MaterialTheme.colorScheme.onEditorialSurface
        } else {
            androidx.compose.ui.graphics.Color.Transparent
        },
        contentColor = if (selected) {
            MaterialTheme.colorScheme.editorialSurface
        } else {
            MaterialTheme.colorScheme.onEditorialSurface
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = contentDescription)
        }
    }
}
