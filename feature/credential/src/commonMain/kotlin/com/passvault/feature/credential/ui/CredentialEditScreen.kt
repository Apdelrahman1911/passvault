@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.passvault.feature.credential.ui

import com.passvault.core.designsystem.components.dockAwareBottomPadding
import com.passvault.core.designsystem.platform.projectDialogTestTags
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.layout.FlowRow
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.text.UiText
import com.passvault.core.designsystem.text.resolve
import org.jetbrains.compose.resources.stringResource

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import io.github.apdelrahman1911.nativecmpkit.ui.button.AdaptiveIconButton
import io.github.apdelrahman1911.nativecmpkit.ui.dialog.AdaptiveAlertDialog
import io.github.apdelrahman1911.nativecmpkit.ui.dialog.uikit.AlertDialogIosActionStyle
import io.github.apdelrahman1911.nativecmpkit.ui.progress.AdaptiveCircularProgressIndicator
import io.github.apdelrahman1911.nativecmpkit.ui.toggle.AdaptiveSwitch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.designsystem.components.EditorialPageHeader
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.EditorialStatusBanner
import com.passvault.core.designsystem.platform.passVaultTopAppBarColors
import com.passvault.core.designsystem.platform.scaffoldVerticalScroll
import com.passvault.core.designsystem.tokens.ComponentSpacing
import com.passvault.core.designsystem.tokens.Spacing
import com.passvault.core.domain.model.CredentialType
import com.passvault.feature.credential.presentation.CredentialViewModel
import com.passvault.feature.credential.ui.components.CredentialAttachmentSection
import com.passvault.feature.credential.ui.components.CustomFieldsEditor
import com.passvault.feature.credential.ui.components.FolderSelector
import com.passvault.feature.credential.ui.components.TotpEnrollmentSection

@Composable
fun CredentialEditScreen(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
    modifier: Modifier = Modifier,
    typeSelector: @Composable () -> Unit = {},
) {
    if (state.isLoading) {
        CredentialEditLoading(modifier)
    } else {
        CredentialEditContent(
            state = state,
            onEvent = onEvent,
            modifier = modifier,
            typeSelector = typeSelector,
        )
    }

    if (state.showDiscardConfirmation) {
        DiscardChangesDialog(onEvent = onEvent)
    }
}

@Composable
private fun CredentialEditLoading(modifier: Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AdaptiveCircularProgressIndicator()
    }
}

@Composable
private fun CredentialEditContent(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
    modifier: Modifier,
    typeSelector: @Composable () -> Unit,
) {
    Scaffold(
        modifier = modifier,
        topBar = { CredentialEditTopBar(state, onEvent) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = ComponentSpacing.formMaxWidth)
                    .fillMaxWidth()
                    .scaffoldVerticalScroll(rememberScrollState(), padding)
                    .padding(
                        start = ComponentSpacing.screenHorizontal,
                        end = ComponentSpacing.screenHorizontal,
                        bottom = dockAwareBottomPadding(),
                    ),
                verticalArrangement = Arrangement.spacedBy(ComponentSpacing.sectionSpacing),
            ) {
                CredentialEditHeader(state)
                typeSelector()
                CredentialFormPanel(state, onEvent)
                CredentialEditError(state, onEvent)
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun CredentialEditTopBar(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    TopAppBar(
        title = {},
        navigationIcon = {
            AdaptiveIconButton(
                modifier = Modifier.padding(start = Spacing.sm).testTag("nav.back"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnCancelClick) },
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(Res.string.action_back),
                )
            }
        },
        actions = {
            TextButton(
                modifier = Modifier.testTag("credential.save"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnSaveClick) },
                enabled = state.canSave,
            ) {
                if (state.isSaving) {
                    AdaptiveCircularProgressIndicator(modifier = Modifier.size(18.dp))
                } else {
                    Text(stringResource(Res.string.action_save))
                }
            }
        },
        colors = passVaultTopAppBarColors(),
    )
}

@Composable
private fun CredentialEditHeader(state: CredentialViewModel.CredentialState) {
    EditorialPageHeader(
        eyebrow = stringResource(Res.string.ui_encrypted_vault),
        title = if (state.isNewCredential) {
            stringResource(Res.string.ui_new_credential)
        } else {
            stringResource(Res.string.ui_edit_credential)
        },
    )
}

@Composable
private fun CredentialFormPanel(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    EditorialPanel(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(Spacing.lg),
    ) {
        CredentialTitleAndFolder(state, onEvent)
        TagSelector(state, onEvent)
        CredentialAccountFields(state, onEvent)
        CredentialPasswordEditor(state, onEvent)
        if (state.credentialType == CredentialType.Login) {
            TotpEnrollmentSection(state = state, onEvent = onEvent)
        }
        CredentialUrlEditor(state, onEvent)
        CredentialNotesEditor(state, onEvent)
        CredentialCustomFieldsEditor(state, onEvent)
        FavoriteToggle(state.isFavorite, onEvent)
        CredentialAttachmentSection(state = state, onEvent = onEvent)
    }
}

@Composable
private fun CredentialTitleAndFolder(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    OutlinedTextField(
        value = state.title,
        onValueChange = { onEvent(CredentialViewModel.CredentialEvent.OnTitleChanged(it)) },
        label = { Text(stringResource(Res.string.ui_title)) },
        supportingText = state.titleError?.let { error -> { Text(error.resolve()) } },
        isError = state.titleError != null,
        modifier = Modifier.testTag("credential.title").fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
    )
    FolderSelector(
        folders = state.folders,
        selectedFolderId = state.folderId,
        isLoading = state.isLoadingFolders,
        loadFailed = state.folderLoadFailed,
        onFolderSelected = { folderId ->
            onEvent(CredentialViewModel.CredentialEvent.OnFolderChanged(folderId?.value))
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun TagSelector(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    if (state.availableTags.isEmpty()) return
    Text(stringResource(Res.string.credential_tag_selector))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        state.availableTags.forEach { tag ->
            val selected = tag.id in state.tagIds
            FilterChip(
                modifier = Modifier.testTag("credential.tag.${tag.id.value}"),
                selected = selected,
                onClick = {
                    val ids = if (selected) state.tagIds - tag.id else state.tagIds + tag.id
                    onEvent(CredentialViewModel.CredentialEvent.OnTagsChanged(ids.map { it.value }))
                },
                label = { Text(tag.name) },
            )
        }
    }
}

@Composable
private fun CredentialAccountFields(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    OutlinedTextField(
        value = state.username,
        onValueChange = { onEvent(CredentialViewModel.CredentialEvent.OnUsernameChanged(it)) },
        label = { Text(stringResource(Res.string.ui_username)) },
        modifier = Modifier.testTag("credential.username").fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
    )
    OutlinedTextField(
        value = state.email,
        onValueChange = { onEvent(CredentialViewModel.CredentialEvent.OnEmailChanged(it)) },
        label = { Text(stringResource(Res.string.ui_email_optional)) },
        modifier = Modifier.testTag("credential.email").fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Email,
            imeAction = ImeAction.Next,
        ),
    )
}

@Composable
private fun CredentialPasswordEditor(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    SecureTextField(
        revealModifier = Modifier.testTag("credential.reveal"),
        value = state.password,
        onValueChange = { onEvent(CredentialViewModel.CredentialEvent.OnPasswordChanged(it)) },
        label = stringResource(Res.string.ui_password_optional),
        modifier = Modifier.testTag("credential.password").fillMaxWidth(),
        generateModifier = Modifier.testTag("credential.generate"),
        onGenerateClick = {
            onEvent(CredentialViewModel.CredentialEvent.OnGeneratePasswordClick)
        },
        supportingText = stringResource(
            Res.string.ui_keep_this_value_private_it_stays_encrypted_in_the_vaul,
        ),
        imeAction = ImeAction.Done,
        keyboardActions = KeyboardActions(
            onDone = { onEvent(CredentialViewModel.CredentialEvent.OnSaveClick) },
        ),
    )
    if (state.password.isNotEmpty()) {
        PasswordStrengthBar(state.passwordStrength)
    }
}

@Composable
private fun CredentialUrlEditor(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    UrlEditor(
        urls = state.urls,
        urlErrors = state.urlErrors,
        onUrlChanged = { index, value ->
            onEvent(CredentialViewModel.CredentialEvent.OnUrlChanged(index, value))
        },
        onUrlAdded = { onEvent(CredentialViewModel.CredentialEvent.OnUrlAdded("")) },
        onUrlRemoved = { index ->
            onEvent(CredentialViewModel.CredentialEvent.OnUrlRemoved(index))
        },
    )
}

@Composable
private fun CredentialNotesEditor(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    OutlinedTextField(
        value = state.notes,
        onValueChange = { onEvent(CredentialViewModel.CredentialEvent.OnNotesChanged(it)) },
        label = { Text(stringResource(Res.string.ui_notes_optional)) },
        modifier = Modifier.testTag("credential.notes").fillMaxWidth(),
        minLines = 4,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
    )
}

@Composable
private fun CredentialCustomFieldsEditor(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    CustomFieldsEditor(
        fields = state.customFields,
        onAdd = { name, value, isSecret ->
            onEvent(
                CredentialViewModel.CredentialEvent.OnCustomFieldAdded(name, value, isSecret),
            )
        },
        onRemove = { fieldId ->
            onEvent(CredentialViewModel.CredentialEvent.OnCustomFieldRemoved(fieldId))
        },
        onUpdate = { fieldId, name, value, isSecret ->
            onEvent(
                CredentialViewModel.CredentialEvent.OnCustomFieldUpdated(
                    fieldId,
                    name,
                    value,
                    isSecret,
                ),
            )
        },
    )
}

@Composable
private fun FavoriteToggle(
    isFavorite: Boolean,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("credential.favorite")
            .toggleable(
                value = isFavorite,
                role = Role.Switch,
                onValueChange = {
                    onEvent(CredentialViewModel.CredentialEvent.OnFavoriteChanged(it))
                },
            )
            .padding(vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
            contentDescription = null,
            tint = if (isFavorite) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(stringResource(Res.string.action_favorite), modifier = Modifier.weight(1f))
        AdaptiveSwitch(checked = isFavorite, onCheckedChange = null)
    }
}

@Composable
private fun CredentialEditError(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    val message = state.errorMessage ?: return
    EditorialStatusBanner(
        modifier = Modifier.testTag("credential.error"),
        icon = Icons.Default.Error,
        title = if (state.isNewCredential) {
            stringResource(Res.string.ui_new_credential)
        } else {
            stringResource(Res.string.ui_edit_credential)
        },
        message = message.resolve(),
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        action = {
            TextButton(
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnDismissError) },
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
            ) {
                Text(stringResource(Res.string.ui_dismiss))
            }
        },
    )
}

@Composable
private fun DiscardChangesDialog(
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    val discardLabel = stringResource(Res.string.ui_discard)
    val keepEditingLabel = stringResource(Res.string.ui_keep_editing)
    AdaptiveAlertDialog(
        onConfirm = { onEvent(CredentialViewModel.CredentialEvent.OnDiscardConfirm) },
        onDismiss = { onEvent(CredentialViewModel.CredentialEvent.OnDiscardCancel) },
        confirmText = discardLabel,
        dismissText = keepEditingLabel,
        title = stringResource(Res.string.ui_discard_changes),
        text = stringResource(Res.string.ui_your_unsaved_changes_will_be_removed),
        iosConfirmButtonStyle = AlertDialogIosActionStyle.Destructive,
        iosDismissButtonStyle = AlertDialogIosActionStyle.Cancel,
        modifier = Modifier.projectDialogTestTags().testTag("dialog.discard"),
        materialConfirmButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.confirm"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnDiscardConfirm) },
            ) {
                Text(
                    text = discardLabel,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        materialDismissButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.cancel"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnDiscardCancel) },
            ) {
                Text(keepEditingLabel)
            }
        },
    )
}

@Composable
private fun UrlEditor(
    urls: List<String>,
    urlErrors: Map<Int, UiText>,
    onUrlChanged: (Int, String) -> Unit,
    onUrlAdded: () -> Unit,
    onUrlRemoved: (Int) -> Unit,
) {
    val visibleUrls = if (urls.isEmpty()) listOf("") else urls
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(Res.string.ui_websites), style = MaterialTheme.typography.titleSmall)
        visibleUrls.forEachIndexed { index, url ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { onUrlChanged(index, it) },
                    label = {
                        Text(
                            if (index == 0) {
                                stringResource(Res.string.ui_website_url)
                            } else {
                                stringResource(Res.string.ui_additional_url)
                            },
                        )
                    },
                    leadingIcon = {
                        Icon(Icons.Default.Link, contentDescription = null)
                    },
                    supportingText = urlErrors[index]?.let { error -> { Text(error.resolve()) } },
                    isError = urlErrors[index] != null,
                    modifier = Modifier.testTag("credential.url").weight(1f),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Next,
                    ),
                )
                if (visibleUrls.size > 1) {
                    AdaptiveIconButton(
                        modifier = Modifier.testTag("credential.removeUrl"),
                        onClick = { onUrlRemoved(index) },
                    ) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = stringResource(Res.string.ui_remove_url),
                        )
                    }
                }
            }
        }
        TextButton(modifier = Modifier.testTag("credential.addUrl"), onClick = onUrlAdded) {
            Icon(Icons.Default.Add, contentDescription = null)
            Spacer(modifier = Modifier.width(4.dp))
            Text(stringResource(Res.string.ui_add_another_website))
        }
    }
}

@Composable
private fun PasswordStrengthBar(
    strength: CredentialViewModel.PasswordStrength,
    modifier: Modifier = Modifier,
) {
    val color = passwordStrengthColor(strength)
    val label = passwordStrengthLabel(strength)
    Column(modifier = modifier.fillMaxWidth()) {
        androidx.compose.material3.LinearProgressIndicator(
            progress = { passwordStrengthProgress(strength) },
            modifier = Modifier.fillMaxWidth(),
            color = color,
        )
        if (label.isNotEmpty()) {
            Text(
                label,
                style = MaterialTheme.typography.bodySmall,
                color = color,
            )
        }
    }
}

@Composable
private fun passwordStrengthColor(strength: CredentialViewModel.PasswordStrength): Color =
    when (strength) {
        CredentialViewModel.PasswordStrength.EMPTY -> MaterialTheme.colorScheme.outline
        CredentialViewModel.PasswordStrength.TOO_SHORT,
        CredentialViewModel.PasswordStrength.VERY_WEAK,
        CredentialViewModel.PasswordStrength.WEAK,
        -> MaterialTheme.colorScheme.error
        CredentialViewModel.PasswordStrength.FAIR -> MaterialTheme.colorScheme.tertiary
        CredentialViewModel.PasswordStrength.GOOD,
        CredentialViewModel.PasswordStrength.STRONG,
        CredentialViewModel.PasswordStrength.VERY_STRONG,
        -> MaterialTheme.colorScheme.primary
    }

@Composable
private fun passwordStrengthLabel(strength: CredentialViewModel.PasswordStrength): String =
    when (strength) {
        CredentialViewModel.PasswordStrength.EMPTY -> ""
        CredentialViewModel.PasswordStrength.TOO_SHORT -> stringResource(Res.string.ui_too_short)
        CredentialViewModel.PasswordStrength.VERY_WEAK ->
            stringResource(Res.string.password_strength_very_weak)
        CredentialViewModel.PasswordStrength.WEAK ->
            stringResource(Res.string.password_strength_weak)
        CredentialViewModel.PasswordStrength.FAIR ->
            stringResource(Res.string.password_strength_fair)
        CredentialViewModel.PasswordStrength.GOOD ->
            stringResource(Res.string.password_strength_good)
        CredentialViewModel.PasswordStrength.STRONG ->
            stringResource(Res.string.password_strength_strong)
        CredentialViewModel.PasswordStrength.VERY_STRONG ->
            stringResource(Res.string.password_strength_very_strong)
    }

private fun passwordStrengthProgress(strength: CredentialViewModel.PasswordStrength): Float =
    when (strength) {
        CredentialViewModel.PasswordStrength.EMPTY -> 0f
        CredentialViewModel.PasswordStrength.TOO_SHORT -> 0.1f
        CredentialViewModel.PasswordStrength.VERY_WEAK -> 0.2f
        CredentialViewModel.PasswordStrength.WEAK -> 0.4f
        CredentialViewModel.PasswordStrength.FAIR -> 0.6f
        CredentialViewModel.PasswordStrength.GOOD -> 0.8f
        CredentialViewModel.PasswordStrength.STRONG -> 0.9f
        CredentialViewModel.PasswordStrength.VERY_STRONG -> 1f
    }
