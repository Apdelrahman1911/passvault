package com.passvault.shared.navigation.adapters

import com.passvault.core.designsystem.components.EditorialRowDivider
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.MoveDown
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import io.github.nativra.ui.button.AdaptiveIconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.passvault.core.domain.model.SensitiveText
import com.passvault.feature.health.presentation.VaultHealthSummary
import com.passvault.feature.vault.presentation.VaultViewModel
import org.koin.compose.koinInject
import com.passvault.feature.backup.ui.MigrationActions
import com.passvault.feature.settings.ui.DeveloperActions
import com.passvault.feature.settings.ui.SecurityCommand
import com.passvault.feature.settings.ui.SyncDeviceActions
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.passvault.core.designsystem.components.EditorialNavigationGroup
import com.passvault.core.designsystem.components.EditorialNavigationRow
import com.passvault.core.designsystem.components.EditorialPageHeader
import com.passvault.core.designsystem.components.dockAwareBottomPadding
import com.passvault.core.designsystem.platform.passVaultTopAppBarColors
import com.passvault.core.designsystem.platform.scaffoldVerticalScroll
import com.passvault.core.designsystem.tokens.Spacing
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import com.passvault.core.navigation.ExpansionPage
import com.passvault.core.navigation.SettingsRoute
import com.passvault.core.navigation.BackDisposition
import com.passvault.shared.navigation.entryNavigationToken
import com.passvault.shared.navigation.RouteAdapterContext
import com.passvault.shared.navigation.RegisterBackDisposition
import com.passvault.feature.settings.ui.SyncAndDevicesScreen
import com.passvault.feature.settings.ui.SyncDeviceState
import com.passvault.feature.settings.ui.AdvancedSecurityScreen
import com.passvault.feature.settings.ui.AdvancedSecurityState
import com.passvault.feature.settings.ui.DeveloperToolsScreen
import com.passvault.feature.settings.ui.DeveloperState
import com.passvault.feature.settings.ui.McpAccessActions
import com.passvault.feature.settings.ui.McpAccessScreen
import com.passvault.feature.settings.ui.McpAccessState

/** Provide the current unlocked session's capabilities at the authenticated navigation host. */
data class ExpansionBindings(
    val createEncryptedFile: (suspend (
        title: String, folder: com.passvault.core.domain.model.FolderId?, expiresAt: Long?,
    ) -> com.passvault.core.domain.model.CredentialId?)? = null,
    val catalog: CatalogSession? = null,
    val configureScheduledBackup: (suspend () -> Unit)? = null,
    val createEncryptedShare: (suspend () -> Unit)? = null,
    val migration: MigrationActions? = null,
    val devices: SyncDeviceState = SyncDeviceState(),
    val deviceActions: SyncDeviceActions? = null,
    val security: AdvancedSecurityState = AdvancedSecurityState(),
    val securityAction: ((SecurityCommand) -> Unit)? = null,
    val developer: DeveloperState = DeveloperState(),
    val developerActions: DeveloperActions? = null,
    val mcp: McpAccessState = McpAccessState(),
    val mcpActions: McpAccessActions? = null,
    val rotateVaultKey: (suspend (SensitiveText, SensitiveText) -> Unit)? = null,
    val compareVaultHealth: (suspend () -> List<VaultHealthSummary>)? = null,
    val syncControls: (@Composable () -> Unit)? = null,
    val panels: Map<ExpansionPanel, @Composable (dismiss: () -> Unit) -> Unit> = emptyMap(),
)

enum class ExpansionPanel {
    RecoveryKit,
    EmergencyAccess,
    AuditLog,
    ScheduledBackups,
    EncryptedSharing,
    DeveloperVaultProfiles,
}

/** Returned capabilities must authorize each operation against the supplied unlocked session. */
fun interface PlatformExpansionProvider {
    fun observe(session: com.passvault.core.domain.model.SessionId): kotlinx.coroutines.flow.Flow<ExpansionBindings>
}

/** The host serializes access against lock. A transition closes the current slot before the operation
 * and rebinds all repositories to the catalog selection before allowing another unlock. */
interface CatalogSession {
    suspend fun access(operation: suspend (com.passvault.core.database.multivault.VaultCatalogRepository) -> Unit)
    suspend fun transition(operation: suspend (com.passvault.core.database.multivault.VaultCatalogRepository) -> Unit)
    suspend fun delete(id: String, password: com.passvault.core.domain.model.SensitiveText) =
        transition { it.deleteWithWipe(id, password) }
}

internal val LocalExpansionSession = compositionLocalOf<com.passvault.core.domain.model.SessionId?> { null }
internal val LocalExpansionBindings = compositionLocalOf { ExpansionBindings() }

private val ExpansionPage.title get() = when (this) {
    ExpansionPage.Migration -> Res.string.exp_migration
    ExpansionPage.Sync -> Res.string.exp_sync
    ExpansionPage.AdvancedSecurity -> Res.string.exp_security
    ExpansionPage.DeveloperTools -> Res.string.exp_dev
    ExpansionPage.McpAccess -> Res.string.exp_mcp_access
}

private val ExpansionPage.summary get() = when (this) {
    ExpansionPage.Migration -> Res.string.exp_migration_summary
    ExpansionPage.Sync -> Res.string.exp_sync_summary
    ExpansionPage.AdvancedSecurity -> Res.string.exp_security_summary
    ExpansionPage.DeveloperTools -> Res.string.exp_dev_summary
    ExpansionPage.McpAccess -> Res.string.exp_mcp_access_summary
}

private val ExpansionPage.icon get() = when (this) {
    ExpansionPage.Migration -> Icons.Default.MoveDown
    ExpansionPage.Sync -> Icons.Default.Devices
    ExpansionPage.AdvancedSecurity -> Icons.Default.Shield
    ExpansionPage.DeveloperTools -> Icons.Default.Terminal
    ExpansionPage.McpAccess -> Icons.Default.Terminal
}

/** Settings-style row (icon badge, title, summary, chevron) leading to an expansion page. */
@Composable
internal fun ExpansionLink(page: ExpansionPage, navigate: (ExpansionPage) -> Unit) {
    EditorialNavigationRow(
        icon = page.icon,
        title = stringResource(page.title),
        subtitle = stringResource(page.summary),
        onClick = { navigate(page) },
    )
}

@Composable
internal fun ExpansionEntry(context: RouteAdapterContext, route: SettingsRoute.Expansion) {
    val bindings = LocalExpansionBindings.current
    val token = entryNavigationToken(context.navigator, route)
    var panel by remember(route, LocalExpansionSession.current) { mutableStateOf<ExpansionPanel?>(null) }
    fun opener(destination: ExpansionPanel): (() -> Unit)? =
        if (destination in bindings.panels) ({ panel = destination }) else null
    RegisterBackDisposition(
        coordinator = context.backCoordinator,
        token = token,
        disposition = if (panel != null) BackDisposition.HandleInPlace else BackDisposition.PopNow,
        blocksForwardNavigation = panel != null,
        handleInPlace = { panel = null },
    )
    ExpansionPageScaffold(route.page, onBack = { context.backCoordinator.requestBack() }) {
        ExpansionPageContent(context, route, token, bindings, ::opener)
    }
    panel?.let { selected -> bindings.panels[selected]?.invoke { panel = null } }
}

@Composable
private fun ExpansionPageContent(
    context: RouteAdapterContext,
    route: SettingsRoute.Expansion,
    token: com.passvault.core.navigation.NavigationToken,
    bindings: ExpansionBindings,
    opener: (ExpansionPanel) -> (() -> Unit)?,
) {
    when (route.page) {
        ExpansionPage.Migration -> MigrationControls(bindings.migration)
        ExpansionPage.Sync -> {
            val openSharing = opener(ExpansionPanel.EncryptedSharing)
            SyncAndDevicesScreen(
                bindings.devices,
                bindings.deviceActions,
                onOpenEncryptedSharing = openSharing,
                providerControls = bindings.syncControls,
                shareControls = {
                    if (openSharing == null && bindings.createEncryptedShare != null) {
                        ItemAction(Res.string.exp_envelope) { bindings.createEncryptedShare.invoke() }
                    }
                },
            )
        }
        ExpansionPage.AdvancedSecurity -> {
            val items = koinInject<com.passvault.shared.di.VaultItemAccess>()
            EditorialNavigationGroup(title = stringResource(Res.string.security_hygiene)) {
                TrashControls(items) {
                    context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
                }
                EditorialRowDivider()
                EditorialNavigationRow(
                    icon = Icons.Default.HealthAndSafety,
                    title = stringResource(Res.string.ui_open_password_health),
                    onClick = {
                        context.openInTab(
                            destination = com.passvault.core.navigation.TopLevelDestination.GENERATOR,
                            route = com.passvault.core.navigation.HealthRoute.Health,
                            resetStack = false,
                            token = token,
                        )
                    },
                )
            }
            val showSchedule = ExpansionPanel.ScheduledBackups !in bindings.panels
            if (showSchedule && bindings.configureScheduledBackup != null) {
                ItemAction(Res.string.item_schedule) { bindings.configureScheduledBackup.invoke() }
            }
            SharedAdvancedSecurity(bindings, opener)
        }
        ExpansionPage.DeveloperTools -> DeveloperToolsScreen(
            bindings.developer,
            bindings.developerActions,
            onOpenDevVaultProfiles = opener(ExpansionPanel.DeveloperVaultProfiles),
            onOpenMcpAccess = bindings.mcpActions?.let {
                { context.push(SettingsRoute.Expansion(ExpansionPage.McpAccess), token) }
            },
        )
        ExpansionPage.McpAccess -> McpAccessScreen(bindings.mcp, bindings.mcpActions)
    }
}

/** Settings chrome: pinned mirrored back button, editorial header, and readable column. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExpansionPageScaffold(
    page: ExpansionPage,
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    AdaptiveIconButton(
                        modifier = Modifier.padding(start = 8.dp).testTag("nav.back"),
                        onClick = onBack,
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(Res.string.ui_go_back),
                        )
                    }
                },
                colors = passVaultTopAppBarColors(),
            )
        },
    ) { paddingValues ->
        Box(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                Modifier
                    .widthIn(max = 760.dp)
                    .fillMaxWidth()
                    .scaffoldVerticalScroll(rememberScrollState(), paddingValues)
                    .padding(
                        start = 20.dp,
                        top = 4.dp,
                        end = 20.dp,
                        bottom = dockAwareBottomPadding(Spacing.xl),
                    ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                EditorialPageHeader(
                    eyebrow = stringResource(Res.string.action_settings),
                    title = stringResource(page.title),
                    subtitle = stringResource(page.summary),
                )
                content()
                Spacer(Modifier.height(Spacing.xl))
            }
        }
    }
}

@Composable
private fun SharedAdvancedSecurity(bindings: ExpansionBindings, opener: (ExpansionPanel) -> (() -> Unit)?) {
    val rotate = bindings.rotateVaultKey
    var showRotation by remember(rotate) { mutableStateOf(false) }
    AdvancedSecurityScreen(
        state = bindings.security,
        onEvent = bindings.securityAction,
        kdfControls = { VaultKdfControls() },
        onRotateVaultKey = rotate?.let { { showRotation = true } },
        onOpenRecoveryKit = opener(ExpansionPanel.RecoveryKit),
        onOpenEmergencyAccess = opener(ExpansionPanel.EmergencyAccess),
        onOpenAuditLog = opener(ExpansionPanel.AuditLog),
        onOpenScheduledBackups = opener(ExpansionPanel.ScheduledBackups),
    )
    if (showRotation && rotate != null) {
        RotateVaultKeyDialog(rotate) { showRotation = false }
    }
}

internal class VaultHealthComparison(val load: suspend () -> List<VaultHealthSummary>)

internal fun ExpansionBindings.withSharedFallback(shared: ExpansionBindings) = copy(
    createEncryptedFile = createEncryptedFile ?: shared.createEncryptedFile,
    rotateVaultKey = rotateVaultKey ?: shared.rotateVaultKey,
    catalog = catalog ?: shared.catalog,
    configureScheduledBackup = configureScheduledBackup ?: shared.configureScheduledBackup,
    createEncryptedShare = createEncryptedShare ?: shared.createEncryptedShare,
    migration = migration ?: shared.migration,
    devices = chooseExpansionState(devices, SyncDeviceState(), deviceActions, shared.devices),
    deviceActions = deviceActions ?: shared.deviceActions,
    syncControls = syncControls ?: shared.syncControls,
    security = chooseExpansionState(security, AdvancedSecurityState(), securityAction, shared.security),
    securityAction = securityAction ?: shared.securityAction,
    developer = chooseExpansionState(developer, DeveloperState(), developerActions, shared.developer),
    developerActions = developerActions ?: shared.developerActions,
    mcp = chooseExpansionState(mcp, McpAccessState(), mcpActions, shared.mcp),
    mcpActions = mcpActions ?: shared.mcpActions,
    compareVaultHealth = compareVaultHealth ?: shared.compareVaultHealth,
    panels = shared.panels + panels,
)

private fun <T> chooseExpansionState(state: T, default: T, actions: Any?, fallback: T): T =
    if (actions != null || state != default) state else fallback
