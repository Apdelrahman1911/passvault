@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    io.github.nativra.ui.ExperimentalNativraUiApi::class,
)

package com.passvault.feature.credential.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.PassVaultAdaptiveDropDown
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.platform.projectDialogTestTags
import com.passvault.core.domain.model.Folder
import com.passvault.core.domain.model.FolderId
import io.github.nativra.ui.dropdown.AdaptiveDropDownItem
import io.github.nativra.ui.uikit.UIKitImage
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun FolderSelector(
    folders: List<Folder>,
    selectedFolderId: FolderId?,
    isLoading: Boolean,
    loadFailed: Boolean,
    onFolderSelected: (FolderId?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    var anchorWidth by remember { mutableIntStateOf(0) }
    val menuWidth = with(LocalDensity.current) { anchorWidth.toDp() }
    // Material menus query intrinsic height. Give the lazy viewport an explicit size.
    val menuHeight = (48.dp * (folders.size.coerceAtMost(6) + 1)).coerceAtMost(320.dp)
    val enabled = !isLoading && !loadFailed
    val noFolderLabel = stringResource(Res.string.ui_no_folder)
    val selectedFolder = folders.firstOrNull { it.id == selectedFolderId }
    val selectedLabel = selectedFolderLabel(selectedFolder, selectedFolderId, isLoading)
    val iosItems = buildIosFolderMenuItems(
        folders = folders,
        selectedFolderId = selectedFolderId,
        noFolderLabel = noFolderLabel,
        onSelect = { folderId ->
            expanded = false
            onFolderSelected(folderId)
        },
    )

    Box(modifier = modifier.fillMaxWidth().onSizeChanged { anchorWidth = it.width }) {
        FolderSelectorField(
            selectedLabel = selectedLabel,
            expanded = expanded,
            enabled = enabled,
            loadFailed = loadFailed,
            onClick = { if (enabled) expanded = true },
            modifier = Modifier.fillMaxWidth(),
        )
        PassVaultAdaptiveDropDown(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            iosItems = iosItems,
        ) {
            FolderSelectorOptions(
                modifier = Modifier.width(menuWidth).height(menuHeight),
                folders = folders,
                selectedFolderId = selectedFolderId,
                onFolderSelected = { folderId ->
                    expanded = false
                    onFolderSelected(folderId)
                },
            )
        }
    }
}

private fun buildIosFolderMenuItems(
    folders: List<Folder>,
    selectedFolderId: FolderId?,
    noFolderLabel: String,
    onSelect: (FolderId?) -> Unit,
): List<AdaptiveDropDownItem> = buildList {
    add(
        AdaptiveDropDownItem(
            title = noFolderLabel,
            iosIcon = if (selectedFolderId == null) UIKitImage.SystemName("checkmark") else null,
            onClick = { onSelect(null) },
        ),
    )
    folders.forEach { folder ->
        add(
            AdaptiveDropDownItem(
                title = folder.name,
                iosIcon = if (selectedFolderId == folder.id) UIKitImage.SystemName("checkmark") else null,
                onClick = { onSelect(folder.id) },
            ),
        )
    }
}

@Composable
private fun selectedFolderLabel(
    selectedFolder: Folder?,
    selectedFolderId: FolderId?,
    isLoading: Boolean,
): String = when {
    isLoading && selectedFolderId != null -> stringResource(Res.string.ui_loading_folders)
    selectedFolderId == null -> stringResource(Res.string.ui_no_folder)
    selectedFolder != null -> selectedFolder.name
    else -> stringResource(Res.string.ui_folder_unavailable)
}

@Composable
private fun FolderSelectorField(
    selectedLabel: String,
    expanded: Boolean,
    enabled: Boolean,
    loadFailed: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val folderLabel = stringResource(Res.string.ui_folder)
    val loadErrorText = stringResource(Res.string.error_folder_load)
    val accessibilitySummary = if (loadFailed) {
        "$folderLabel: $selectedLabel. $loadErrorText"
    } else {
        "$folderLabel: $selectedLabel"
    }
    val fieldColors = if (enabled) {
        OutlinedTextFieldDefaults.colors(
            disabledTextColor = scheme.onSurface,
            disabledBorderColor = if (loadFailed) scheme.error else scheme.outline,
            disabledLeadingIconColor = scheme.onSurfaceVariant,
            disabledTrailingIconColor = scheme.onSurfaceVariant,
            disabledLabelColor = if (loadFailed) scheme.error else scheme.onSurfaceVariant,
            disabledSupportingTextColor = if (loadFailed) scheme.error else scheme.onSurfaceVariant,
        )
    } else {
        OutlinedTextFieldDefaults.colors()
    }
    Box(
        modifier = modifier
            .testTag("credential.folder")
            .semantics(mergeDescendants = true) {
                role = Role.DropdownList
                contentDescription = accessibilitySummary
                text = AnnotatedString(selectedLabel)
            }
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        // Decorative field: clear its inner semantics so enabled=false does not leak
        // SemanticsProperties.Disabled onto the active dropdown Box.
        OutlinedTextField(
            value = selectedLabel,
            onValueChange = {},
            modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
            readOnly = true,
            singleLine = true,
            enabled = false,
            isError = loadFailed,
            colors = fieldColors,
            label = { Text(folderLabel) },
            leadingIcon = { Icon(Icons.Default.Folder, contentDescription = null) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            supportingText = if (loadFailed) {
                { Text(loadErrorText) }
            } else {
                null
            },
        )
    }
}

@Composable
private fun FolderSelectorOptions(
    modifier: Modifier,
    folders: List<Folder>,
    selectedFolderId: FolderId?,
    onFolderSelected: (FolderId?) -> Unit,
) {
    LazyColumn(modifier = modifier.projectDialogTestTags().testTag("credential.folderOption")) {
        item {
            FolderOption(
                optionId = "none",
                label = stringResource(Res.string.ui_no_folder),
                selected = selectedFolderId == null,
                onClick = { onFolderSelected(null) },
            )
        }
        items(folders, key = { it.id.value }) { folder ->
            FolderOption(
                optionId = "id.${folder.id.value}",
                label = folder.name,
                selected = selectedFolderId == folder.id,
                onClick = { onFolderSelected(folder.id) },
            )
        }
    }
}

@Composable
private fun FolderOption(
    optionId: String,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        modifier = Modifier.testTag("credential.folderOption.$optionId"),
        text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        onClick = onClick,
        trailingIcon = if (selected) {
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
