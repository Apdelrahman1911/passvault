package com.passvault.feature.vault.ui

import com.passvault.core.designsystem.platform.projectDialogTestTags
import com.passvault.core.designsystem.components.AdaptiveVaultWorkspace
import androidx.compose.ui.platform.testTag
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.stringResource

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import com.passvault.core.designsystem.components.PassVaultAdaptiveDropDown
import io.github.nativra.ui.ExperimentalNativraUiApi
import io.github.nativra.ui.button.AdaptiveButton
import io.github.nativra.ui.dialog.AdaptiveAlertDialog
import io.github.nativra.ui.dialog.uikit.AlertDialogIosActionStyle
import io.github.nativra.ui.dropdown.AdaptiveDropDownItem
import io.github.nativra.ui.progress.AdaptiveCircularProgressIndicator
import io.github.nativra.ui.uikit.UIKitImage
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextAlign
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.dockAwareBottomPadding
import com.passvault.core.designsystem.text.resolve
import com.passvault.core.designsystem.tokens.ComponentSpacing
import com.passvault.core.designsystem.tokens.Spacing
import com.passvault.core.domain.model.CredentialType
import com.passvault.feature.vault.presentation.VaultViewModel
import com.passvault.feature.vault.presentation.itemKind
import com.passvault.feature.vault.ui.components.CredentialCard
import com.passvault.feature.vault.ui.components.badgeType
import com.passvault.feature.vault.ui.components.CredentialRow
import com.passvault.feature.vault.ui.components.FolderSidebar
import com.passvault.feature.vault.ui.components.FilterChips
import com.passvault.feature.vault.ui.components.TagCloud

val LocalVaultCatalogControls = androidx.compose.runtime.compositionLocalOf<(@Composable () -> Unit)?> { null }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CredentialListScreen(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
    modifier: Modifier = Modifier,
    detail: (@Composable () -> Unit)? = null,
    initialRailWidth: Dp = 256.dp,
    initialItemsWidth: Dp = 340.dp,
    onSplitWidthsChanged: (Dp, Dp) -> Unit = { _, _ -> },
) {
    AdaptiveVaultWorkspace(
        rail = { VaultRail(state, onEvent) },
        items = { AdaptiveCredentialContent(state, onEvent) },
        inspector = detail ?: {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(stringResource(Res.string.workspace_select_item))
            }
        },
        mobile = { CompactCredentialList(state, onEvent) },
        inspecting = detail != null,
        modifier = modifier,
        initialRailWidth = initialRailWidth,
        initialItemsWidth = initialItemsWidth,
        onSplitWidthsChanged = onSplitWidthsChanged,
    )

    if (state.showNewFolderDialog) {
        NewFolderDialog(state, onEvent)
    }

    state.folderPendingDeletion?.let { folder ->
        DeleteFolderDialog(folder.name, state.isDeletingFolder, onEvent)
    }
}

@Composable
private fun NewFolderDialog(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
) {
    val folderError = state.folderError?.resolve()
    AlertDialog(
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 16.dp)
            .projectDialogTestTags()
            .testTag("dialog.createFolder"),
        onDismissRequest = { onEvent(VaultViewModel.VaultEvent.OnDismissNewFolder) },
        title = { Text(stringResource(Res.string.ui_new_folder)) },
        text = {
            OutlinedTextField(
                modifier = Modifier.testTag("vault.folder.name"),
                value = state.newFolderName,
                onValueChange = {
                    onEvent(VaultViewModel.VaultEvent.OnNewFolderNameChanged(it))
                },
                label = { Text(stringResource(Res.string.ui_folder_name)) },
                singleLine = true,
                isError = folderError != null,
                supportingText = folderError?.let { error -> { Text(error) } },
            )
        },
        confirmButton = {
            FolderDialogButton(
                text = Res.string.action_create,
                isWorking = state.isCreatingFolder,
                enabled = state.canCreateFolder,
                onClick = { onEvent(VaultViewModel.VaultEvent.OnCreateFolderClick) },
            )
        },
        dismissButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.cancel"),
                onClick = { onEvent(VaultViewModel.VaultEvent.OnDismissNewFolder) },
                enabled = !state.isCreatingFolder,
            ) {
                Text(stringResource(Res.string.action_cancel))
            }
        },
    )
}

@Composable
private fun DeleteFolderDialog(
    folderName: String,
    isDeleting: Boolean,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
) {
    val deleteLabel = stringResource(Res.string.action_delete)
    val cancelLabel = stringResource(Res.string.action_cancel)
    AdaptiveAlertDialog(
        onConfirm = {
            if (!isDeleting) onEvent(VaultViewModel.VaultEvent.OnConfirmDeleteFolder)
        },
        onDismiss = {
            if (!isDeleting) onEvent(VaultViewModel.VaultEvent.OnDismissDeleteFolder)
        },
        confirmText = deleteLabel,
        dismissText = cancelLabel,
        title = stringResource(Res.string.ui_delete_folder_title, folderName),
        text = stringResource(Res.string.ui_delete_folder_message),
        iosConfirmButtonStyle = AlertDialogIosActionStyle.Destructive,
        iosDismissButtonStyle = AlertDialogIosActionStyle.Cancel,
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 16.dp)
            .projectDialogTestTags()
            .testTag("dialog.deleteFolder"),
        materialIcon = {
            Icon(
                Icons.Default.Delete,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        materialConfirmButton = {
            FolderDialogButton(
                text = Res.string.action_delete,
                isWorking = isDeleting,
                enabled = !isDeleting,
                destructive = true,
                onClick = { onEvent(VaultViewModel.VaultEvent.OnConfirmDeleteFolder) },
            )
        },
        materialDismissButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.cancel"),
                onClick = { onEvent(VaultViewModel.VaultEvent.OnDismissDeleteFolder) },
                enabled = !isDeleting,
            ) {
                Text(cancelLabel)
            }
        },
    )
}

@Composable
private fun FolderDialogButton(
    text: org.jetbrains.compose.resources.StringResource,
    isWorking: Boolean,
    enabled: Boolean,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    TextButton(modifier = Modifier.testTag("dialog.confirm"), onClick = onClick, enabled = enabled) {
        if (isWorking) {
            AdaptiveCircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
            val color = if (destructive) {
                MaterialTheme.colorScheme.error
            } else {
                androidx.compose.ui.graphics.Color.Unspecified
            }
            Text(text = stringResource(text), color = color)
        }
    }
}

@Composable
private fun CompactCredentialList(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.testTag("vault.row").fillMaxSize(),
        contentPadding = PaddingValues(bottom = dockAwareBottomPadding(Spacing.xl)),
        verticalArrangement = Arrangement.spacedBy(ComponentSpacing.listItemSpacing),
    ) {
        item {
            CompactListHeader(state, onEvent)
        }
        when {
            state.isLoading -> item { CredentialListLoading(Modifier.fillParentMaxSize()) }
            state.isEmpty -> item {
                EmptyState(
                    hasCredentials = state.hasCredentials,
                    onAddClick = { onEvent(VaultViewModel.VaultEvent.OnAddCredentialClick) },
                    onClearFilters = { clearCredentialFilters(onEvent) },
                    modifier = Modifier.fillMaxWidth(),
                    compact = true,
                )
            }
            else -> items(items = state.filteredCredentials, key = { it.id.value }) { credential ->
                CredentialCard(
                    credential = credential,
                    onClick = { onEvent(VaultViewModel.VaultEvent.OnCredentialClick(credential.id)) },
                    onFavoriteClick = {
                        onEvent(VaultViewModel.VaultEvent.OnCredentialFavoriteClick(credential.id))
                    },
                    modifier = Modifier.testTag("vault.row.${credential.id.value}").fillMaxWidth()
                        .padding(horizontal = ComponentSpacing.screenHorizontal),
                )
            }
        }
    }
}

/**
 * Phone header above the item list: grouped vault card, one edge-to-edge row of quick filters, one row holding
 * the sort and item-type selectors, then the folder row. Each control row keeps a consistent 8dp rhythm so the
 * first credential appears well above the fold even on 320dp phones.
 */
@Composable
private fun CompactListHeader(state: VaultViewModel.VaultState, onEvent: (VaultViewModel.VaultEvent) -> Unit) {
    Column(
        modifier = Modifier.padding(top = 0.dp, bottom = 0.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        LocalVaultCatalogControls.current?.let { catalog ->
            Box(Modifier.padding(horizontal = ComponentSpacing.screenHorizontal)) { catalog() }
        }
        FilterChips(
            activeFilter = state.activeFilter,
            onFilterChanged = { onEvent(VaultViewModel.VaultEvent.OnFilterChanged(it)) },
            contentPadding = PaddingValues(horizontal = ComponentSpacing.screenHorizontal),
        )
        ListOrderingControls(
            state = state,
            onEvent = onEvent,
            modifier = Modifier.padding(horizontal = ComponentSpacing.screenHorizontal),
        )
        CompactFolderFilters(state, onEvent)
        CredentialTagFilters(
            state = state,
            onEvent = onEvent,
            modifier = Modifier.padding(horizontal = ComponentSpacing.screenHorizontal),
        )
    }
}

/** Sort and item-type selectors share one wrapping row of compact chips. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ListOrderingControls(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
    modifier: Modifier = Modifier,
    includeCategory: Boolean = true,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        SortSelector(
            sortOrder = state.sortOrder,
            onSortChanged = { onEvent(VaultViewModel.VaultEvent.OnSortChanged(it)) },
        )
        if (includeCategory) CategorySelector(state, onEvent)
    }
}

@Composable
private fun CompactFolderFilters(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
) {
    val selectedFolderId = state.selectedFolderId
    val canDeleteSelectedFolder =
        selectedFolderId != null && state.folders.any { it.id == selectedFolderId }
    LazyRow(
        modifier = Modifier.testTag("vault.folder.row"),
        contentPadding = PaddingValues(horizontal = ComponentSpacing.screenHorizontal),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        item {
            FolderFilterChip(
                modifier = Modifier.testTag("vault.folder.all"),
                label = stringResource(Res.string.ui_all_folders),
                selected = state.selectedFolderId == null,
                onClick = { onEvent(VaultViewModel.VaultEvent.OnFolderSelected(null)) },
            )
        }
        items(state.folders, key = { it.id.value }) { folder ->
            FolderFilterChip(
                modifier = Modifier.testTag("vault.folder.row.${folder.id.value}"),
                label = folder.name,
                selected = state.selectedFolderId == folder.id,
                onClick = {
                    onEvent(VaultViewModel.VaultEvent.OnFolderSelected(folder.id.value))
                },
            )
        }
        if (canDeleteSelectedFolder && selectedFolderId != null) {
            item(key = "delete-folder") {
                SelectedFolderDeleteChip {
                    onEvent(VaultViewModel.VaultEvent.OnDeleteFolderClick(selectedFolderId))
                }
            }
        }
        item {
            AssistChip(
                modifier = Modifier.testTag("vault.folder.add"),
                onClick = { onEvent(VaultViewModel.VaultEvent.OnNewFolderClick) },
                label = { Text(stringResource(Res.string.ui_new_folder)) },
            )
        }
    }
}

@Composable
private fun FolderFilterChip(modifier: Modifier, label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        modifier = modifier,
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
    )
}

@Composable
private fun SelectedFolderDeleteChip(onClick: () -> Unit) {
    AssistChip(
        modifier = Modifier.testTag("vault.folder.delete"),
        onClick = onClick,
        label = { Text(stringResource(Res.string.ui_delete_folder)) },
        leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null) },
    )
}

@Composable
private fun CredentialTagFilters(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
    modifier: Modifier,
) {
    if (state.tags.isNotEmpty()) {
        TagCloud(
            tags = state.tags,
            selectedTagId = state.selectedTagId,
            onTagSelected = { onEvent(VaultViewModel.VaultEvent.OnTagSelected(it?.value)) },
            modifier = modifier,
        )
    }
}

/**
 * Desktop/tablet navigation rail: vault card, single-row scrollable quick filters, item-type selector and a
 * folder card that hugs its content. Keeping filters on one row and omitting centered-dock bottom clearance
 * ensures Folders and "New folder" stay visible above the fold even on 1024x768 laptop displays.
 */
@Composable
private fun VaultRail(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(
                start = Spacing.md,
                end = Spacing.xs,
                top = Spacing.xs,
                bottom = Spacing.md,
            ),
        verticalArrangement = Arrangement.spacedBy(Spacing.smMd),
    ) {
        val catalog = LocalVaultCatalogControls.current
        if (catalog != null) catalog() else {
            OutlinedButton({ onEvent(VaultViewModel.VaultEvent.OnLockClick) }) {
                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(Spacing.sm))
                Text(stringResource(Res.string.ui_lock_vault))
            }
        }
        FilterChips(
            activeFilter = state.activeFilter,
            onFilterChanged = { onEvent(VaultViewModel.VaultEvent.OnFilterChanged(it)) },
            wrap = false,
        )
        CredentialTagFilters(
            state = state,
            onEvent = onEvent,
            modifier = Modifier,
        )
        CategorySelector(state, onEvent)
        FolderSidebar(
            folders = state.folders,
            selectedFolderId = state.selectedFolderId,
            onFolderSelected = {
                onEvent(VaultViewModel.VaultEvent.OnFolderSelected(it?.value))
            },
            onNewFolder = { onEvent(VaultViewModel.VaultEvent.OnNewFolderClick) },
            onDeleteFolder = {
                onEvent(VaultViewModel.VaultEvent.OnDeleteFolderClick(it))
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
        )
    }
}

@Composable
private fun CategorySelector(state: VaultViewModel.VaultState, onEvent: (VaultViewModel.VaultEvent) -> Unit) {
    val types = remember(state.credentials, state.typedItemMetadata) {
        state.credentials.map { credential ->
            val kind = when (credential.type) {
                is CredentialType.Custom, CredentialType.PaymentCard ->
                    credential.itemKind(state.typedItemMetadata[credential.id])
                else -> null
            }
            credential.type to kind
        }.distinct()
    }
    if (types.isEmpty() && state.category == null) return
    var expanded by remember { mutableStateOf(false) }
    val filtered = state.category != null
    val categoryChoices = listOf(null to null) + types
    val categoryIosItems = categoryChoices.map { (type, kind) ->
        val selected = state.category == type && state.typedItemKind == kind
        AdaptiveDropDownItem(
            title = categoryLabel(type, kind),
            iosIcon = if (selected) UIKitImage.SystemName("checkmark") else null,
            onClick = {
                expanded = false
                onEvent(VaultViewModel.VaultEvent.CategorySelected(type, kind))
            },
        )
    }
    Box {
        AssistChip(
            onClick = { expanded = true },
            label = { Text(categoryLabel(state.category, state.typedItemKind), maxLines = 1) },
            leadingIcon = { Icon(Icons.Default.Category, contentDescription = null, Modifier.size(18.dp)) },
            trailingIcon = { Icon(Icons.Default.ArrowDropDown, contentDescription = null, Modifier.size(18.dp)) },
            colors = if (filtered) {
                AssistChipDefaults.assistChipColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    labelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            } else {
                AssistChipDefaults.assistChipColors()
            },
        )
        @OptIn(ExperimentalNativraUiApi::class)
        PassVaultAdaptiveDropDown(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            iosItems = categoryIosItems,
        ) {
            categoryChoices.forEach { (type, kind) ->
                DropdownMenuItem(
                    text = { Text(categoryLabel(type, kind)) },
                    onClick = {
                        expanded = false
                        onEvent(VaultViewModel.VaultEvent.CategorySelected(type, kind))
                    },
                )
            }
        }
    }
}

private val categoryLabels = mapOf(
    "CREDIT_CARD" to Res.string.item_credit,
    "DEBIT_CARD" to Res.string.item_debit,
    "PASSPORT" to Res.string.vault_type_passport,
    "SSH_KEY" to Res.string.vault_type_ssh_key,
    "DRIVERS_LICENSE" to Res.string.vault_type_drivers_license,
    "DATABASE_CREDENTIAL" to Res.string.vault_type_database,
    "SERVER_CREDENTIAL" to Res.string.vault_type_server,
    "BANK_ACCOUNT" to Res.string.vault_type_bank_account,
    "ENCRYPTED_FILE" to Res.string.item_file,
    "CERTIFICATE" to Res.string.item_certificate,
    "CUSTOM_TEMPLATE" to Res.string.vault_type_custom_template,
)

@Composable
private fun categoryLabel(type: CredentialType?, kind: String?): String {
    categoryLabels[kind]?.let { return stringResource(it) }
    return when (type) {
        is CredentialType.Custom -> type.id
        null -> stringResource(Res.string.workspace_all_types)
        else -> stringResource(type.badgeType().label)
    }
}

@Composable
private fun AdaptiveCredentialContent(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        Box(Modifier.padding(start = Spacing.md, end = Spacing.md, top = Spacing.xs)) {
            if (state.isSearchActive) {
                VaultSearchHeader(
                    query = state.searchQuery,
                    onQueryChanged = { onEvent(VaultViewModel.VaultEvent.OnSearchQueryChanged(it)) },
                    onDismiss = { onEvent(VaultViewModel.VaultEvent.OnSearchDismiss) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                VaultSearchLauncher(
                    onClick = { onEvent(VaultViewModel.VaultEvent.OnSearchClick) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        ListOrderingControls(
            state = state,
            onEvent = onEvent,
            includeCategory = false,
            modifier = Modifier.padding(horizontal = Spacing.md),
        )
        AdaptiveCredentialCollection(state, onEvent)
    }
}

@Composable
private fun AdaptiveCredentialCollection(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
) {
    when {
        state.isLoading -> CredentialListLoading(Modifier.fillMaxSize())
        state.isEmpty -> EmptyState(
            hasCredentials = state.hasCredentials,
            onAddClick = { onEvent(VaultViewModel.VaultEvent.OnAddCredentialClick) },
            onClearFilters = { clearCredentialFilters(onEvent) },
            modifier = Modifier.fillMaxSize(),
        )
        else -> AdaptiveCredentialRows(state, onEvent)
    }
}

@Composable
private fun AdaptiveCredentialRows(
    state: VaultViewModel.VaultState,
    onEvent: (VaultViewModel.VaultEvent) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.testTag("vault.row").fillMaxSize(),
        contentPadding = PaddingValues(
            start = Spacing.md,
            end = Spacing.md,
            top = Spacing.xs,
            bottom = dockAwareBottomPadding(Spacing.smMd),
        ),
        verticalArrangement = Arrangement.spacedBy(ComponentSpacing.listItemSpacing),
    ) {
        items(items = state.filteredCredentials, key = { it.id.value }) { credential ->
            CredentialRow(
                credential = credential,
                onClick = {
                    onEvent(VaultViewModel.VaultEvent.OnCredentialClick(credential.id))
                },
                onFavoriteClick = {
                    onEvent(
                        VaultViewModel.VaultEvent.OnCredentialFavoriteClick(credential.id),
                    )
                },
                modifier = Modifier.testTag("vault.row.${credential.id.value}").fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun CredentialListLoading(modifier: Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        AdaptiveCircularProgressIndicator()
    }
}

private fun clearCredentialFilters(onEvent: (VaultViewModel.VaultEvent) -> Unit) {
    onEvent(VaultViewModel.VaultEvent.OnSearchDismiss)
    onEvent(
        VaultViewModel.VaultEvent.OnFilterChanged(VaultViewModel.CredentialFilter.ALL),
    )
    onEvent(VaultViewModel.VaultEvent.OnFolderSelected(null))
    onEvent(VaultViewModel.VaultEvent.OnTagSelected(null))
    onEvent(VaultViewModel.VaultEvent.CategorySelected(null))
}

@Composable
private fun EmptyState(
    hasCredentials: Boolean,
    onAddClick: () -> Unit,
    onClearFilters: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val containerModifier = modifier
        .testTag(if (hasCredentials) "vault.noResults" else "vault.empty")
        .then(if (compact) Modifier else Modifier.verticalScroll(rememberScrollState()))
        .padding(
            start = ComponentSpacing.screenHorizontal,
            end = ComponentSpacing.screenHorizontal,
            top = if (compact) 0.dp else Spacing.lg,
            bottom = if (compact) Spacing.sm else dockAwareBottomPadding(Spacing.lg),
        )
    Box(
        modifier = containerModifier,
        contentAlignment = Alignment.TopCenter,
    ) {
        EditorialPanel(
            modifier = Modifier.widthIn(max = 520.dp),
            contentPadding = if (compact) {
                PaddingValues(horizontal = Spacing.md, vertical = Spacing.sm)
            } else {
                PaddingValues(Spacing.xl)
            },
            verticalArrangement = Arrangement.spacedBy(
                if (compact) Spacing.xs else ComponentSpacing.cardContentSpacing,
            ),
        ) {
            if (!compact) EmptyStateIcon(compact = false)
            EmptyStateCopy(hasCredentials, compact = compact)
            EmptyStateAction(hasCredentials, onAddClick, onClearFilters)
        }
    }
}

@Composable
private fun EmptyStateIcon(compact: Boolean = false) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(
            modifier = Modifier.size(if (compact) 40.dp else 72.dp),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(if (compact) 20.dp else 32.dp),
                )
            }
        }
    }
}

@Composable
private fun EmptyStateCopy(hasCredentials: Boolean, compact: Boolean = false) {
    Text(
        text = if (hasCredentials) {
            stringResource(Res.string.ui_no_matching_credentials)
        } else {
            stringResource(Res.string.empty_state_vault_title)
        },
        style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
        color = MaterialTheme.colorScheme.onBackground,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        text = if (hasCredentials) {
            stringResource(Res.string.ui_try_clearing_a_filter_or_changing_your_search)
        } else {
            stringResource(Res.string.ui_add_your_first_credential_to_get_started)
        },
        style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun EmptyStateAction(
    hasCredentials: Boolean,
    onAddClick: () -> Unit,
    onClearFilters: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (hasCredentials) {
            OutlinedButton(
                onClick = onClearFilters,
                modifier = Modifier.testTag("vault.clearFilters").heightIn(min = ComponentSpacing.touchTargetMin),
            ) {
                Text(stringResource(Res.string.ui_clear_filters))
            }
        } else {
            AdaptiveButton(
                onClick = onAddClick,
                modifier = Modifier.testTag("vault.create").heightIn(min = ComponentSpacing.touchTargetMin),
            ) {
                Text(stringResource(Res.string.ui_add_credential))
            }
        }
    }
}

@OptIn(ExperimentalNativraUiApi::class)
@Composable
private fun SortSelector(
    sortOrder: VaultViewModel.SortOrder,
    onSortChanged: (VaultViewModel.SortOrder) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val iosItems = VaultViewModel.SortOrder.entries.map { option ->
        AdaptiveDropDownItem(
            title = stringResource(option.label()),
            iosIcon = if (option == sortOrder) UIKitImage.SystemName("checkmark") else null,
            onClick = {
                expanded = false
                onSortChanged(option)
            },
        )
    }
    Box(modifier = modifier) {
        AssistChip(
            onClick = { expanded = true },
            label = { Text(stringResource(sortOrder.label()), maxLines = 1) },
            leadingIcon = {
                Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = null, modifier = Modifier.size(18.dp))
            },
            trailingIcon = {
                Icon(Icons.Default.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp))
            },
        )
        PassVaultAdaptiveDropDown(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            iosItems = iosItems,
        ) {
            VaultViewModel.SortOrder.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(stringResource(option.label())) },
                    onClick = {
                        expanded = false
                        onSortChanged(option)
                    },
                    trailingIcon = if (option == sortOrder) {
                        {
                            Icon(
                                Icons.Default.Check,
                                contentDescription = stringResource(Res.string.ui_selected),
                            )
                        }
                    } else {
                        null
                    },
                )
            }
        }
    }
}


private fun VaultViewModel.SortOrder.label() = when (this) {
    VaultViewModel.SortOrder.NAME_ASC -> Res.string.ui_name_a_z
    VaultViewModel.SortOrder.NAME_DESC -> Res.string.ui_name_z_a
    VaultViewModel.SortOrder.LAST_USED -> Res.string.ui_recently_used
    VaultViewModel.SortOrder.CREATED -> Res.string.ui_newest_first
    VaultViewModel.SortOrder.LAST_MODIFIED -> Res.string.vault_sort_last_modified
}
