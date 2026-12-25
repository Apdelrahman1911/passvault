@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.passvault.feature.credential.ui

import com.passvault.core.designsystem.platform.projectDialogTestTags
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.text.resolve
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import io.github.nativra.ui.dialog.AdaptiveAlertDialog
import io.github.nativra.ui.dialog.uikit.AlertDialogIosActionStyle
import io.github.nativra.ui.progress.AdaptiveCircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import io.github.nativra.ui.button.AdaptiveIconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.passvault.core.designsystem.components.EditorialActionRow
import com.passvault.core.designsystem.components.EditorialNavigationRow
import com.passvault.core.designsystem.components.EditorialPageHeader
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.EditorialSectionLabel
import com.passvault.core.designsystem.components.dockAwareBottomPadding
import com.passvault.core.designsystem.theme.PassVaultTextStyles
import com.passvault.core.designsystem.components.EditorialStatusBanner
import com.passvault.core.designsystem.platform.passVaultTopAppBarColors
import com.passvault.core.designsystem.platform.scaffoldVerticalScroll
import com.passvault.core.designsystem.tokens.ComponentSpacing
import com.passvault.core.designsystem.tokens.Spacing
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.PasswordScore
import com.passvault.core.domain.model.SensitiveText
import com.passvault.feature.credential.presentation.CredentialViewModel
import com.passvault.feature.credential.ui.components.CredentialAttachmentSection
import kotlinx.coroutines.delay

@Composable
fun CredentialDetailScreen(
    state: CredentialViewModel.CredentialState,
    credentialId: CredentialId,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
    onNavigateToEdit: (CredentialId) -> Unit,
    modifier: Modifier = Modifier,
    itemActions: (@Composable () -> Unit)? = null,
    encryptedTrash: Boolean = false,
    onPermanentDelete: ((CredentialId) -> Unit)? = null,
    onClearHistory: ((CredentialId) -> Unit)? = null,
) {
    val composedActions: @Composable () -> Unit = {
        itemActions?.invoke()
        onClearHistory?.takeIf { state.isCredentialLoaded && !state.isBusy }?.let { callback ->
            ConfirmCredentialAction(
                credentialId = credentialId,
                tag = "clearCredentialHistory",
                title = Res.string.credential_clear_history,
                message = Res.string.credential_clear_history_message,
                onConfirm = callback,
            )
        }
        onPermanentDelete?.takeIf { state.isCredentialLoaded && !state.isBusy }?.let { callback ->
            ConfirmCredentialAction(
                credentialId = credentialId,
                tag = "permanentlyDeleteCredential",
                title = Res.string.ui_delete_credential_permanently,
                message = Res.string.ui_delete_credential_backup_warning,
                onConfirm = callback,
            )
        }
    }
    val hasActions = itemActions != null || onClearHistory != null || onPermanentDelete != null
    if (state.isLoading) {
        CredentialDetailLoading(modifier)
    } else {
        CredentialDetailContent(
            state = state,
            credentialId = credentialId,
            onNavigateToEdit = onNavigateToEdit,
            onEvent = onEvent,
            modifier = modifier,
            itemActions = if (hasActions) composedActions else null,
        )
    }
    if (state.showDeleteConfirmation) {
        DeleteCredentialDialog(onEvent = onEvent, encryptedTrash = encryptedTrash)
    }
}

@Composable
private fun CredentialDetailLoading(modifier: Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AdaptiveCircularProgressIndicator()
    }
}

@Composable
private fun CredentialDetailContent(
    state: CredentialViewModel.CredentialState,
    credentialId: CredentialId,
    onNavigateToEdit: (CredentialId) -> Unit,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
    modifier: Modifier,
    itemActions: (@Composable () -> Unit)?,
) {
    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Box(
            modifier = Modifier.fillMaxSize().imePadding(),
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
                verticalArrangement = Arrangement.spacedBy(Spacing.smMd),
            ) {
                CredentialDetailTopBar(state, credentialId, onNavigateToEdit, onEvent)
                EditorialPageHeader(
                    eyebrow = stringResource(Res.string.ui_encrypted_vault),
                    title = state.displayTitle.resolve(),
                )
                CredentialErrorBanner(state, onEvent)
                CredentialLoginFields(state, onEvent)
                if (state.totpConfiguration != null) {
                    TotpCodeCard(
                        state = state,
                        onCopy = { onEvent(CredentialViewModel.CredentialEvent.OnCopyTotpClick) },
                    )
                }
                CredentialUrlsAndNotes(state, onEvent)
                CredentialCustomFields(state, onEvent)
                CredentialSensitiveLists(state, onEvent)
                if (state.passwordHistory.isNotEmpty()) {
                    PasswordHistoryCard(state, onEvent)
                }
                CredentialHealthCard(state)
                itemActions?.let { actions -> CredentialActionsGroup(actions) }
                CredentialAttachmentSection(state = state, onEvent = onEvent)
                Spacer(modifier = Modifier.size(Spacing.sm))
            }
        }
    }
}

@Composable
private fun CredentialDetailTopBar(
    state: CredentialViewModel.CredentialState,
    credentialId: CredentialId,
    onNavigateToEdit: (CredentialId) -> Unit,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    TopAppBar(
        title = {},
        windowInsets = WindowInsets(0, 0, 0, 0),
        navigationIcon = {
            AdaptiveIconButton(
                modifier = Modifier.testTag("nav.back"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnBackClick) },
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(Res.string.action_back),
                )
            }
        },
        actions = {
            AdaptiveIconButton(
                modifier = Modifier.testTag("credential.edit"),
                onClick = { onNavigateToEdit(credentialId) },
                enabled = state.isCredentialLoaded && !state.isBusy,
            ) {
                Icon(
                    Icons.Default.Edit,
                    contentDescription = stringResource(Res.string.ui_edit_credential),
                )
            }
            Spacer(modifier = Modifier.width(Spacing.sm))
            AdaptiveIconButton(
                modifier = Modifier.padding(end = Spacing.xs).testTag("credential.delete"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnDeleteClick) },
                enabled = state.isCredentialLoaded && !state.isBusy,
            ) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = stringResource(Res.string.ui_delete_credential),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        },
        colors = passVaultTopAppBarColors(),
    )
}

@Composable
private fun CredentialErrorBanner(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    state.errorMessage?.let { message ->
        EditorialStatusBanner(
            modifier = Modifier.testTag("credential.error"),
            icon = Icons.Default.Error,
            title = state.displayTitle.resolve(),
            message = message.resolve(),
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            action = {
                TextButton(
                    onClick = { onEvent(CredentialViewModel.CredentialEvent.OnDismissError) },
                ) {
                    Text(
                        stringResource(Res.string.ui_dismiss),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            },
        )
    }
}

@Composable
private fun CredentialLoginFields(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    CredentialField(
        label = stringResource(Res.string.ui_title),
        value = state.title,
        onCopy = null,
        isPassword = false,
    )
        if (state.username.isNotBlank()) {
            CredentialField(
                stringResource(Res.string.ui_username),
                state.username,
                onCopy = { onEvent(CredentialViewModel.CredentialEvent.OnCopyUsernameClick) },
                copyModifier = Modifier.testTag("credential.copyUser"),
                isPassword = false,
                forceLtr = true,
            )
        }
        if (state.email.isNotBlank()) {
            CredentialField(
                stringResource(Res.string.ui_email),
                state.email,
                onCopy = { onEvent(CredentialViewModel.CredentialEvent.OnCopyEmailClick) },
                isPassword = false,
                forceLtr = true,
            )
        }
    if (state.password.isNotEmpty()) {
        CredentialField(
            stringResource(Res.string.ui_password),
            state.password,
            onCopy = { onEvent(CredentialViewModel.CredentialEvent.OnCopyPasswordClick) },
            copyModifier = Modifier.testTag("credential.copyPassword"),
            isPassword = true,
        )
    }
}

@Composable
private fun CredentialUrlsAndNotes(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    state.urls.forEach { url ->
        CredentialField(
            label = stringResource(Res.string.ui_website),
            value = url,
            onCopy = null,
            isPassword = false,
            forceLtr = true,
            action = {
                TextButton(
                    modifier = Modifier.testTag("credential.openUrl"),
                    onClick = {
                        onEvent(CredentialViewModel.CredentialEvent.OnLaunchUrlClick(url))
                    },
                ) {
                    Text(stringResource(Res.string.ui_open))
                    Icon(
                        Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            },
        )
    }
    if (state.notes.isNotBlank()) {
        CredentialField(
            label = stringResource(Res.string.ui_notes),
            value = state.notes,
            onCopy = null,
            isPassword = false,
        )
    }
}

@Composable
private fun CredentialCustomFields(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    state.customFields.forEach { field ->
        val onCopy = {
            onEvent(CredentialViewModel.CredentialEvent.OnCopyCustomFieldClick(field.id))
        }
        if (field.isSecret) {
            SensitiveCredentialField(label = field.name, value = field.value, onCopy = onCopy)
        } else {
            CredentialField(
                label = field.name,
                value = field.value.toStringUnsafe(),
                onCopy = onCopy,
                isPassword = false,
            )
        }
    }
}

@Composable
private fun CredentialSensitiveLists(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    state.recoveryCodes.forEachIndexed { index, value ->
        SensitiveCredentialField(
            label = stringResource(Res.string.ui_recovery_code_number, index + 1),
            value = value,
            onCopy = {
                onEvent(CredentialViewModel.CredentialEvent.OnCopyRecoveryCodeClick(index))
            },
        )
    }
    state.apiKeys.forEachIndexed { index, value ->
        SensitiveCredentialField(
            label = stringResource(Res.string.ui_api_key_number, index + 1),
            value = value,
            onCopy = { onEvent(CredentialViewModel.CredentialEvent.OnCopyApiKeyClick(index)) },
        )
    }
    state.licenseKeys.forEachIndexed { index, value ->
        SensitiveCredentialField(
            label = stringResource(Res.string.ui_license_key_number, index + 1),
            value = value,
            onCopy = {
                onEvent(CredentialViewModel.CredentialEvent.OnCopyLicenseKeyClick(index))
            },
        )
    }
}

/** Item status summary (favorite, password age, health) as a full-width details panel with aligned rows. */
@Composable
private fun CredentialHealthCard(state: CredentialViewModel.CredentialState) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FavoriteStatus(state.isFavorite)
            state.passwordHealth.ageDays?.let { PasswordAgeStatus(it) }
            PasswordHealthStatus(state)
        }
    }
}

/** Groups secondary item actions under one labelled panel matching the field cards above it. */
@Composable
private fun CredentialActionsGroup(actions: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        EditorialSectionLabel(stringResource(Res.string.ui_item_actions))
        EditorialPanel(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            actions()
        }
    }
}

@Composable
private fun FavoriteStatus(isFavorite: Boolean) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            if (isFavorite) {
                stringResource(Res.string.ui_favorite_credential)
            } else {
                stringResource(Res.string.ui_not_a_favorite)
            },
            style = MaterialTheme.typography.titleSmall,
        )
    }
}

@Composable
private fun PasswordAgeStatus(ageDays: Int) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Default.Schedule,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            pluralStringResource(Res.plurals.ui_password_age_days, ageDays, ageDays),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun PasswordHealthStatus(state: CredentialViewModel.CredentialState) {
    val needsAttention = with(state.passwordHealth) { isWeak || isDuplicate || isOld }
    val hasScore = state.passwordHealth.score != PasswordScore.UNKNOWN
    if (!needsAttention && !hasScore) return
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (needsAttention) Icons.Default.Error else Icons.Default.CheckCircle,
            contentDescription = null,
            tint = if (needsAttention) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.primary
            },
        )
        Text(
            text = if (needsAttention) {
                stringResource(Res.string.ui_this_credential_needs_attention_in_password_health)
            } else {
                stringResource(Res.string.ui_no_local_password_health_issue_recorded)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = if (needsAttention) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        )
    }
}

@Composable
private fun DeleteCredentialDialog(
    encryptedTrash: Boolean,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    val tag = if (encryptedTrash) "trashCredential" else "deleteCredential"
    val actionLabel = stringResource(
        if (encryptedTrash) Res.string.item_to_trash else Res.string.credential_delete_permanently_action,
    )
    val cancelLabel = stringResource(Res.string.action_cancel)
    val titleText = stringResource(
        if (encryptedTrash) Res.string.item_to_trash else Res.string.ui_delete_credential_permanently,
    )
    val messageText = stringResource(
        if (encryptedTrash) Res.string.item_trash_notice else Res.string.ui_delete_credential_backup_warning,
    )
    AdaptiveAlertDialog(
        onConfirm = { onEvent(CredentialViewModel.CredentialEvent.OnDeleteConfirm) },
        onDismiss = { onEvent(CredentialViewModel.CredentialEvent.OnDeleteCancel) },
        confirmText = actionLabel,
        dismissText = cancelLabel,
        title = titleText,
        text = messageText,
        iosConfirmButtonStyle = AlertDialogIosActionStyle.Destructive,
        iosDismissButtonStyle = AlertDialogIosActionStyle.Cancel,
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 16.dp)
            .projectDialogTestTags()
            .testTag("dialog." + tag),
        materialConfirmButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.confirm"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnDeleteConfirm) },
            ) {
                Text(
                    text = actionLabel,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        materialDismissButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.cancel"),
                onClick = { onEvent(CredentialViewModel.CredentialEvent.OnDeleteCancel) },
            ) {
                Text(cancelLabel)
            }
        },
    )
}

@Composable
private fun ConfirmCredentialAction(
    credentialId: CredentialId,
    tag: String,
    title: StringResource,
    message: StringResource,
    onConfirm: (CredentialId) -> Unit,
) {
    var open by remember(credentialId) { mutableStateOf(false) }
    val titleText = stringResource(title)
    val cancelLabel = stringResource(Res.string.action_cancel)
    EditorialActionRow(
        icon = if (tag == "clearCredentialHistory") Icons.Default.History else Icons.Default.DeleteForever,
        label = titleText,
        onClick = { open = true },
        modifier = Modifier.testTag("credential." + tag),
        destructive = true,
    )
    if (!open) return
    AdaptiveAlertDialog(
        onConfirm = {
            open = false
            onConfirm(credentialId)
        },
        onDismiss = { open = false },
        confirmText = titleText,
        dismissText = cancelLabel,
        title = titleText,
        text = stringResource(message),
        iosConfirmButtonStyle = AlertDialogIosActionStyle.Destructive,
        iosDismissButtonStyle = AlertDialogIosActionStyle.Cancel,
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 16.dp)
            .projectDialogTestTags()
            .testTag("dialog." + tag),
        materialConfirmButton = {
            TextButton(
                modifier = Modifier.testTag("dialog.confirm"),
                onClick = {
                    open = false
                    onConfirm(credentialId)
                },
            ) { Text(titleText, color = MaterialTheme.colorScheme.error) }
        },
        materialDismissButton = {
            TextButton(modifier = Modifier.testTag("dialog.cancel"), onClick = { open = false }) {
                Text(cancelLabel)
            }
        },
    )
}

@Composable
private fun TotpCodeCard(
    state: CredentialViewModel.CredentialState,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val configuration = state.totpConfiguration ?: return
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(Res.string.ui_totp_code),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            TotpCodeValue(state, onCopy)
            TotpAccountInfo(configuration.issuer, configuration.accountName)
        }
    }
}

@Composable
private fun TotpCodeValue(
    state: CredentialViewModel.CredentialState,
    onCopy: () -> Unit,
) {
    val displayCode = state.currentTotpCode.groupTotpCode()
    if (state.totpGenerationError || displayCode.isEmpty()) {
        Text(
            text = stringResource(Res.string.ui_totp_code_unavailable),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
        return
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(
                text = displayCode,
                style = MaterialTheme.typography.headlineMedium.merge(TotpCodeStyle).copy(
                    textDirection = TextDirection.Ltr,
                ),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.testTag("totp.code").weight(1f),
            )
        }
        AdaptiveIconButton(modifier = Modifier.testTag("totp.copy"), onClick = onCopy) {
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = stringResource(
                    Res.string.ui_copy_value,
                    stringResource(Res.string.ui_totp_code),
                ),
            )
        }
    }
    LinearProgressIndicator(
        progress = { state.totpProgress },
        modifier = Modifier.testTag("totp.remaining").fillMaxWidth(),
    )
    Text(
        text = pluralStringResource(
            Res.plurals.ui_totp_expires_in_seconds,
            state.totpSecondsRemaining,
            state.totpSecondsRemaining,
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onPrimaryContainer,
    )
}

@Composable
private fun TotpAccountInfo(issuer: String?, accountName: String?) {
    val accountLabel = listOfNotNull(issuer, accountName)
        .filter(String::isNotBlank)
        .joinToString(" · ")
    if (accountLabel.isNotEmpty()) {
        Text(
            text = accountLabel,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
    Text(
        text = stringResource(Res.string.ui_totp_device_time_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onPrimaryContainer,
    )
}

private fun String.groupTotpCode(): String = when (length) {
    6 -> "${take(3)} ${drop(3)}"
    8 -> "${take(4)} ${drop(4)}"
    else -> this
}

@Composable
private fun CredentialField(
    label: String,
    value: String,
    onCopy: (() -> Unit)?,
    copyModifier: Modifier = Modifier,
    isPassword: Boolean,
    modifier: Modifier = Modifier,
    forceLtr: Boolean = isPassword,
    action: @Composable (() -> Unit)? = null,
) {
    var visible by remember(value, isPassword) { mutableStateOf(!isPassword) }
    val hiddenDescription = stringResource(Res.string.secure_field_password_hidden)
    LaunchedEffect(visible, value, isPassword) {
        if (visible && isPassword) {
            delay(SENSITIVE_VALUE_REVEAL_MILLIS)
            visible = false
        }
    }

    CredentialFieldCard(
        label = label,
        value = value,
        visible = visible,
        hiddenDescription = hiddenDescription,
        isPassword = isPassword,
        forceLtr = forceLtr,
        onVisibilityClick = { visible = !visible },
        onCopy = onCopy,
        copyModifier = copyModifier,
        modifier = modifier,
        action = action,
    )
}

/** Password history disclosure: a single labelled row that expands masked previous values in place. */
@Composable
private fun PasswordHistoryCard(
    state: CredentialViewModel.CredentialState,
    onEvent: (CredentialViewModel.CredentialEvent) -> Unit,
) {
    var expanded by remember(state.credentialId, state.passwordHistory) { mutableStateOf(false) }
    EditorialPanel(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        EditorialNavigationRow(
            icon = Icons.Default.History,
            title = stringResource(Res.string.credential_history_count, state.passwordHistory.size),
            onClick = { expanded = !expanded },
            modifier = Modifier.testTag("credential.history"),
            trailing = {
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
        )
        if (expanded) {
            Column(
                modifier = Modifier.padding(start = Spacing.sm, end = Spacing.sm, bottom = Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                state.passwordHistory.forEachIndexed { index, entry ->
                    SensitiveCredentialField(
                        label = entry.changedAt.toString(),
                        copyModifier = Modifier.testTag("credential.history.copy.$index"),
                        value = entry.password,
                        onCopy = { onEvent(CredentialViewModel.CredentialEvent.OnCopyHistory(index)) },
                    )
                }
            }
        }
    }
}

/** Keeps wrapped secrets out of immutable UI strings until the user explicitly reveals one. */
@Composable
private fun SensitiveCredentialField(
    label: String,
    value: SensitiveText,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier,
    copyModifier: Modifier = Modifier,
) {
    var visible by remember(value) { mutableStateOf(false) }
    val hiddenDescription = stringResource(Res.string.secure_field_password_hidden)
    LaunchedEffect(visible, value) {
        if (visible) {
            delay(SENSITIVE_VALUE_REVEAL_MILLIS)
            visible = false
        }
    }

    CredentialFieldCard(
        label = label,
        value = if (visible) value.toStringUnsafe() else "",
        visible = visible,
        hiddenDescription = hiddenDescription,
        isPassword = true,
        forceLtr = true,
        onVisibilityClick = { visible = !visible },
        onCopy = onCopy,
        copyModifier = copyModifier,
        modifier = modifier,
        action = null,
    )
}

@Composable
private fun CredentialFieldCard(
    label: String,
    value: String,
    visible: Boolean,
    hiddenDescription: String,
    isPassword: Boolean,
    forceLtr: Boolean,
    onVisibilityClick: () -> Unit,
    onCopy: (() -> Unit)?,
    copyModifier: Modifier = Modifier,
    modifier: Modifier,
    action: @Composable (() -> Unit)?,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            CredentialFieldValueRow(
                label = label,
                value = value,
                visible = visible,
                hiddenDescription = hiddenDescription,
                isPassword = isPassword,
                forceLtr = forceLtr,
                onVisibilityClick = onVisibilityClick,
                onCopy = onCopy,
                copyModifier = copyModifier,
                action = action,
            )
        }
    }
}

@Composable
private fun CredentialFieldValueRow(
    label: String,
    value: String,
    visible: Boolean,
    hiddenDescription: String,
    isPassword: Boolean,
    forceLtr: Boolean,
    onVisibilityClick: () -> Unit,
    onCopy: (() -> Unit)?,
    copyModifier: Modifier = Modifier,
    action: @Composable (() -> Unit)?,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val valueModifier = Modifier.weight(1f).then(
            if (!visible && isPassword) {
                Modifier.clearAndSetSemantics { contentDescription = hiddenDescription }
            } else {
                Modifier
            },
        )
        val baseStyle = when {
            !isPassword -> MaterialTheme.typography.bodyLarge
            visible -> MaterialTheme.typography.bodyLarge.merge(PassVaultTextStyles.SecureText)
            else -> MaterialTheme.typography.bodyLarge.copy(letterSpacing = 2.sp)
        }
        Text(
            text = if (visible) value else "•".repeat(HIDDEN_VALUE_BULLET_COUNT),
            // Revealed secrets use tabular monospace so similar glyphs stay distinguishable; masks keep wide dots.
            style = if (forceLtr) baseStyle.copy(textDirection = TextDirection.Ltr) else baseStyle,
            modifier = valueModifier,
        )
        if (isPassword) {
            AdaptiveIconButton(
                modifier = Modifier.testTag("credential.reveal"),
                onClick = onVisibilityClick,
                colors = fieldIconColors(),
            ) {
                Icon(
                    if (visible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = if (visible) {
                        stringResource(Res.string.ui_hide_value, label)
                    } else {
                        stringResource(Res.string.ui_show_value, label)
                    },
                )
            }
        }
        if (onCopy != null) {
            AdaptiveIconButton(onClick = onCopy, modifier = copyModifier, colors = fieldIconColors()) {
                Icon(
                    Icons.Default.ContentCopy,
                    contentDescription = stringResource(Res.string.ui_copy_value, label),
                )
            }
        }
        action?.invoke()
    }
}

@Composable
private fun fieldIconColors() = IconButtonDefaults.iconButtonColors(
    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

private val TotpCodeStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontFeatureSettings = "tnum",
    letterSpacing = 2.sp,
)

private const val HIDDEN_VALUE_BULLET_COUNT = 12
private const val SENSITIVE_VALUE_REVEAL_MILLIS = 15_000L
