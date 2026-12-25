package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import com.passvault.core.designsystem.generated.resources.error_vault_load
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.History
import io.github.nativra.ui.progress.AdaptiveCircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import com.passvault.core.designsystem.generated.resources.action_back
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.passvault.shared.di.VaultItemAccess
import org.koin.compose.koinInject
import com.passvault.shared.navigation.GeneratedPasswordHandoff
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.action_retry
import com.passvault.core.designsystem.generated.resources.credential_clear_history
import com.passvault.core.designsystem.generated.resources.credential_clear_history_message
import com.passvault.shared.platform.WorkspaceWidths
import com.passvault.shared.platform.loadWorkspaceWidths
import com.passvault.shared.platform.saveWorkspaceWidths
import androidx.navigation3.runtime.EntryProviderScope
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.repository.lockWithBoundedRetry
import com.passvault.core.navigation.BackDisposition
import com.passvault.core.navigation.NavigationToken
import com.passvault.core.navigation.PassVaultRoute
import com.passvault.core.navigation.PassVaultRouteKind
import com.passvault.core.navigation.TopLevelDestination
import com.passvault.core.navigation.VaultRoute
import com.passvault.feature.credential.presentation.CredentialViewModel
import com.passvault.feature.credential.ui.CredentialDetailScreen
import com.passvault.feature.credential.ui.CredentialEditScreen
import com.passvault.feature.vault.presentation.VaultViewModel
import com.passvault.feature.vault.ui.VaultScreen
import com.passvault.shared.navigation.RegisterBackDisposition
import com.passvault.shared.navigation.RouteAdapterContext
import com.passvault.shared.navigation.checkExpected
import com.passvault.shared.navigation.entryNavigationToken
import org.koin.compose.viewmodel.koinViewModel
import org.jetbrains.compose.resources.stringResource

internal val vaultRouteAdapterKinds = setOf(
    PassVaultRouteKind.VAULT_ROOT,
    PassVaultRouteKind.VAULT_CREDENTIAL_DETAIL,
    PassVaultRouteKind.VAULT_CREDENTIAL_CREATE,
    PassVaultRouteKind.VAULT_CREDENTIAL_EDIT,
)

internal fun EntryProviderScope<PassVaultRoute>.vaultRouteAdapters(context: RouteAdapterContext) {
    entry<VaultRoute.Vault> { route -> VaultRootEntry(context, route) }
    entry<VaultRoute.CredentialDetail> { route -> CredentialDetailEntry(context, route) }
    entry<VaultRoute.CredentialCreate> { route -> CredentialCreateEntry(context, route) }
    entry<VaultRoute.CredentialEdit> { route -> CredentialEditEntry(context, route) }
}

@Composable
private fun VaultRootEntry(context: RouteAdapterContext, route: VaultRoute.Vault) {
    val state by context.vaultViewModel.state.collectAsState()
    val token = entryNavigationToken(context.navigator, route)
    val disposition = vaultBackDisposition(state, context.navigator.defaultBackDisposition())
    RegisterBackDisposition(
        coordinator = context.backCoordinator,
        token = token,
        disposition = disposition,
        handleInPlace = {
            when {
                state.quickAccessOpen ->
                    context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.QuickAccess(false))
                state.showNewFolderDialog ->
                    context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnDismissNewFolder)
                state.folderPendingDeletion != null ->
                    context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnDismissDeleteFolder)
                state.isSearchActive ->
                    context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnSearchDismiss)
            }
        },
        blocksForwardNavigation = state.hasBlockingOverlay(),
    )
    ObserveVaultEffects(context, token)
    VaultScreen(
        modifier = Modifier.testTag("screen.vault.root"),
        state = state,
        onEvent = context.vaultViewModel::onEvent,
        showActionDock = false,
    )
}

@Composable
private fun CredentialDetailEntry(context: RouteAdapterContext, route: VaultRoute.CredentialDetail) {
    val viewModel: CredentialViewModel = koinViewModel()
    val state by viewModel.state.collectAsState()
    val token = entryNavigationToken(context.navigator, route)
    RegisterCredentialBack(context, token, viewModel, credentialBackDisposition(state))
    ObserveDetailEffects(context, viewModel, token)
    val items = koinInject<VaultItemAccess>()
    val id = CredentialId(route.credentialId)
    var typed by remember(id) { mutableStateOf<Boolean?>(null) }
    var failed by remember(id) { mutableStateOf(false) }
    var retry by remember(id) { mutableIntStateOf(0) }
    LaunchedEffect(viewModel, id, retry) {
        failed = false
        try {
            typed = items.isTyped(id)
            if (typed == false) viewModel.loadCredential(id)
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: Exception) { failed = true }
    }
    val copied: (CredentialId) -> Unit = { context.openDuplicate(token, it) }
    DisposableEffect(viewModel) { onDispose { viewModel.clearForLock() } }
    val vault by context.vaultViewModel.state.collectAsState()
    ObserveVaultEffects(context, token)
    val widths = remember { loadWorkspaceWidths() }
    com.passvault.feature.vault.ui.CredentialListScreen(
        state = vault,
        initialRailWidth = widths.rail.dp,
        initialItemsWidth = widths.items.dp,
        onSplitWidthsChanged = { rail, list -> saveWorkspaceWidths(WorkspaceWidths(rail.value, list.value)) },
        onEvent = context.vaultViewModel::onEvent,
        detail = {
            when {
                failed -> VaultLoadErrorPane(
                    onRetry = { retry++ },
                    onBack = { context.backCoordinator.requestBack() },
                )
                typed == true -> TypedDetailEntry(context, token, items, id, copied)
                typed == false -> {
                    val expiry = vault.credentials.firstOrNull { it.id == id }?.expiresAt?.toEpochMilliseconds()
                    CredentialDetailScreen(
                        encryptedTrash = true,
                        itemActions = {
                            LegacyItemActions(items, id, expiry, copied, { viewModel.loadCredential(id) }) {
                                context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
                            }
                        },
                        modifier = Modifier.testTag("screen.vault.credential-detail"),
                        state = state,
                        credentialId = id,
                        onEvent = viewModel::onEvent,
                        onNavigateToEdit = { id -> context.push(VaultRoute.CredentialEdit(id.value), token) },
                    )
                }
                else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    AdaptiveCircularProgressIndicator()
                }
            }
        },
    )
}

@Composable
private fun TypedDetailEntry(
    context: RouteAdapterContext,
    token: NavigationToken,
    items: VaultItemAccess,
    id: CredentialId,
    copied: (CredentialId) -> Unit,
) {
    ItemDetails(
        items, id,
        changed = {
            context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
            context.popAfterGuard(token)
        },
        copied = copied,
        copySensitive = context::copySensitive,
        currentEntry = context.navigator.isCurrentEntry(token),
        onBack = { context.backCoordinator.requestBack() },
        onEdit = { context.push(VaultRoute.CredentialEdit(id.value), token) },
    )
}

private fun RouteAdapterContext.openDuplicate(token: NavigationToken, id: CredentialId) {
    vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
    replaceCurrent(VaultRoute.CredentialDetail(id.value), token)
}

@Composable
private fun LegacyItemActions(
    items: VaultItemAccess,
    id: CredentialId,
    expiry: Long?,
    copied: (CredentialId) -> Unit,
    reload: () -> Unit,
    refresh: () -> Unit,
) {
    DuplicateAction(items, id, copied, icon = Icons.Default.ContentCopy)
    ConfirmItemAction(
        Res.string.credential_clear_history,
        Res.string.credential_clear_history_message,
        icon = Icons.Default.History,
    ) {
        items.repository.clearHistory(id)
        reload()
    }
    LegacyExpiryAction(items, id, expiry) {
        refresh()
        reload()
    }
}

@Composable
private fun CredentialCreateEntry(context: RouteAdapterContext, route: VaultRoute.CredentialCreate) {
    val viewModel: CredentialViewModel = koinViewModel()
    val state by viewModel.state.collectAsState()
    val token = entryNavigationToken(context.navigator, route)
    var type by remember(route) { mutableStateOf(VaultItemType.LOGIN) }
    if (type == VaultItemType.LOGIN) {
        RegisterCredentialBack(context, token, viewModel, credentialBackDisposition(state))
    } else {
        RegisterBackDisposition(context.backCoordinator, token, BackDisposition.PopNow)
    }
    ObserveCredentialEffects(
        context = context,
        viewModel = viewModel,
        token = token,
        onSaveCompleted = { id ->
            context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
            if (id == null) {
                context.popAfterGuard(token)
            } else {
                context.replaceCurrent(VaultRoute.CredentialDetail(id.value), token)
            }
        },
    )
    val handoff = koinInject<GeneratedPasswordHandoff>()
    LaunchedEffect(viewModel, route.folderId) {
        viewModel.createNewCredential(CredentialType.Login)
        handoff.consume()?.let { viewModel.onEvent(CredentialViewModel.CredentialEvent.OnPasswordChanged(it)) }
        route.folderId?.let { folderId ->
            viewModel.onEvent(CredentialViewModel.CredentialEvent.OnFolderChanged(folderId))
        }
    }
    if (type == VaultItemType.LOGIN) {
        CredentialEditScreen(
            modifier = Modifier.testTag("screen.vault.credential-create"),
            typeSelector = { ItemTypeSelector(type, !state.isBusy) { type = it } },
            state = state,
            onEvent = viewModel::onEvent,
        )
    } else {
        androidx.compose.runtime.key(type) {
            TypedCreateScreen(
                koinInject(), type, route.folderId, { type = it },
                onBack = { context.backCoordinator.requestBack() },
            ) { id ->
                context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
                context.replaceCurrent(VaultRoute.CredentialDetail(id.value), token)
            }
        }
    }
}

@Composable
private fun CredentialEditEntry(context: RouteAdapterContext, route: VaultRoute.CredentialEdit) {
    val id = CredentialId(route.credentialId)
    val items = koinInject<VaultItemAccess>()
    val token = entryNavigationToken(context.navigator, route)
    var typed by remember(id) { mutableStateOf<Boolean?>(null) }
    var failed by remember(id) { mutableStateOf(false) }
    var retry by remember(id) { mutableIntStateOf(0) }
    LaunchedEffect(id, retry) {
        failed = false
        try {
            typed = items.isTyped(id)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    when {
        failed -> {
            RegisterBackDisposition(context.backCoordinator, token, BackDisposition.PopNow)
            VaultLoadErrorPane(
                onRetry = { retry++ },
                onBack = { context.backCoordinator.requestBack() },
            )
        }
        typed == true -> {
            RegisterBackDisposition(context.backCoordinator, token, BackDisposition.PopNow)
            TypedItemEditor(items, id, { context.backCoordinator.requestBack() }) {
                context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
                context.popThenEnsure(VaultRoute.CredentialDetail(id.value), token)
            }
        }
        typed == false -> LegacyCredentialEditEntry(context, route)
        else -> {
            RegisterBackDisposition(context.backCoordinator, token, BackDisposition.PopNow)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AdaptiveCircularProgressIndicator()
            }
        }
    }
}

@Composable
private fun VaultLoadErrorPane(onRetry: () -> Unit, onBack: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(Res.string.error_vault_load))
        ItemAction(Res.string.action_retry) { onRetry() }
        TextButton(onClick = onBack) { Text(stringResource(Res.string.action_back)) }
    }
}

@Composable
private fun LegacyCredentialEditEntry(context: RouteAdapterContext, route: VaultRoute.CredentialEdit) {
    val viewModel: CredentialViewModel = koinViewModel()
    val state by viewModel.state.collectAsState()
    val token = entryNavigationToken(context.navigator, route)
    RegisterCredentialBack(context, token, viewModel, credentialBackDisposition(state))
    ObserveCredentialEffects(
        context = context,
        viewModel = viewModel,
        token = token,
        onSaveCompleted = {
            context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
            context.popThenEnsure(VaultRoute.CredentialDetail(route.credentialId), token)
        },
    )
    LaunchedEffect(viewModel, route.credentialId) {
        viewModel.loadCredential(CredentialId(route.credentialId), includeHistory = false, startTotpTicker = false)
    }
    CredentialEditScreen(
        modifier = Modifier.testTag("screen.vault.credential-edit"),
        state = state,
        onEvent = viewModel::onEvent,
    )
}

@Composable
private fun ObserveVaultEffects(context: RouteAdapterContext, token: NavigationToken) {
    LaunchedEffect(context.vaultViewModel, token) {
        context.vaultViewModel.effect.collect { effect ->
            if (!context.navigator.isCurrent(token)) return@collect
            when (effect) {
                is VaultViewModel.VaultEffect.NavigateToCredentialDetail ->
                    if (token.route is VaultRoute.CredentialDetail) {
                        if (!context.backCoordinator.canLeaveForForwardNavigation()) return@collect
                        context.replaceCurrent(VaultRoute.CredentialDetail(effect.credentialId.value), token)
                    } else {
                        context.openCredential(effect.credentialId, token)
                    }
                is VaultViewModel.VaultEffect.NavigateToCredentialEdit -> {
                    val route = effect.credentialId?.let { id -> VaultRoute.CredentialEdit(id.value) }
                        ?: VaultRoute.CredentialCreate()
                    context.push(route, token)
                }
                VaultViewModel.VaultEffect.NavigateToSettings ->
                    selectTab(context, TopLevelDestination.SETTINGS, token)
                VaultViewModel.VaultEffect.NavigateToGenerator ->
                    selectTab(context, TopLevelDestination.GENERATOR, token)
                VaultViewModel.VaultEffect.NavigateToTwoFactorCodes ->
                    selectTab(context, TopLevelDestination.TWO_FACTOR_CODES, token)
                VaultViewModel.VaultEffect.LockVault -> if (!context.vaultRepository.lockWithBoundedRetry()) {
                    context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnLockFailed)
                }
            }
        }
    }
}

@Composable
private fun ObserveCredentialEffects(
    context: RouteAdapterContext,
    viewModel: CredentialViewModel,
    token: NavigationToken,
    onNavigateBack: () -> Unit = { context.popAfterGuard(token) },
    onSaveCompleted: (CredentialId?) -> Unit = {},
) {
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(viewModel, token, uriHandler) {
        viewModel.effect.collect { effect ->
            if (!context.navigator.isCurrent(token)) return@collect
            when (effect) {
                CredentialViewModel.CredentialEffect.NavigateBack -> onNavigateBack()
                is CredentialViewModel.CredentialEffect.SaveCompleted -> onSaveCompleted(effect.credentialId)
                is CredentialViewModel.CredentialEffect.CopyToClipboard -> {
                    val copied = context.copySensitive(effect.text)
                    viewModel.onEvent(CredentialViewModel.CredentialEvent.OnCopyResult(copied))
                }
                is CredentialViewModel.CredentialEffect.LaunchUrl -> {
                    // Intentional OS trust-boundary crossing. The credential router emits only an HTTP(S)
                    // URL accepted by normalizeCredentialUrl; the receiving handler may retain or resolve it.
                    val opened = try {
                        uriHandler.openUri(effect.url)
                        true
                    } catch (_: Exception) {
                        false
                    }
                    viewModel.onEvent(CredentialViewModel.CredentialEvent.OnUrlLaunchResult(opened))
                }
            }
        }
    }
}

@Composable
private fun RegisterCredentialBack(
    context: RouteAdapterContext,
    token: NavigationToken,
    viewModel: CredentialViewModel,
    disposition: BackDisposition,
) {
    RegisterBackDisposition(
        coordinator = context.backCoordinator,
        token = token,
        disposition = disposition,
        handleInPlace = { viewModel.onEvent(CredentialViewModel.CredentialEvent.OnBackClick) },
        blocksForwardNavigation = disposition != BackDisposition.PopNow,
    )
}

internal fun credentialBackDisposition(state: CredentialViewModel.CredentialState): BackDisposition = when {
    state.isBusy -> BackDisposition.Blocked
    state.showTotpScanner || state.showTotpReplaceConfirmation || state.showTotpRemoveConfirmation ||
        state.showDeleteConfirmation || state.attachmentRenameTarget != null ||
        state.attachmentDeleteTarget != null || state.showDiscardConfirmation ||
        state.isDirty || state.totpSetupInput.isNotBlank() ->
        BackDisposition.HandleInPlace
    else -> BackDisposition.PopNow
}

private fun VaultViewModel.VaultState.hasBlockingOverlay(): Boolean =
    quickAccessOpen || showNewFolderDialog || folderPendingDeletion != null

internal fun vaultBackDisposition(
    state: VaultViewModel.VaultState,
    defaultDisposition: BackDisposition,
): BackDisposition = if (state.hasBlockingOverlay() || state.isSearchActive) {
    BackDisposition.HandleInPlace
} else {
    defaultDisposition
}

private fun selectTab(
    context: RouteAdapterContext,
    destination: TopLevelDestination,
    token: NavigationToken,
) {
    if (!context.backCoordinator.canLeaveForForwardNavigation()) return
    context.navigator.selectTab(destination, token).checkExpected()
}

@Composable
private fun ObserveDetailEffects(context: RouteAdapterContext, viewModel: CredentialViewModel, token: NavigationToken) {
    ObserveCredentialEffects(
        context = context,
        viewModel = viewModel,
        token = token,
        onNavigateBack = {
            context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
            context.popAfterGuard(token)
        },
    )
}
