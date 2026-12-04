package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.Modifier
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
}

internal val LocalExpansionSession = compositionLocalOf<com.passvault.core.domain.model.SessionId?> { null }
internal val LocalExpansionBindings = compositionLocalOf { ExpansionBindings() }

private val ExpansionPage.title get() = when (this) {
    ExpansionPage.Migration -> Res.string.exp_migration
    ExpansionPage.Sync -> Res.string.exp_sync
    ExpansionPage.AdvancedSecurity -> Res.string.exp_security
    ExpansionPage.DeveloperTools -> Res.string.exp_dev
}

@Composable
internal fun ExpansionLink(page: ExpansionPage, navigate: (ExpansionPage) -> Unit) {
    OutlinedButton(onClick = { navigate(page) }) { Text(stringResource(page.title)) }
}

@Composable
internal fun ExpansionEntry(context: RouteAdapterContext, route: SettingsRoute.Expansion) {
    val bindings = LocalExpansionBindings.current
    val token = entryNavigationToken(context.navigator, route)
    var panel by remember(route, LocalExpansionSession.current) { mutableStateOf<ExpansionPanel?>(null) }
    fun opener(destination: ExpansionPanel): (() -> Unit)? =
        if (destination in bindings.panels) ({ panel = destination }) else null
    RegisterBackDisposition(context.backCoordinator, token, BackDisposition.PopNow)
    Column(
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, top = 24.dp, end = 24.dp, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(onClick = { context.backCoordinator.requestBack() }) {
            Text(stringResource(Res.string.ui_go_back))
        }
        Text(stringResource(route.page.title), style = MaterialTheme.typography.headlineMedium)
        when (route.page) {
            ExpansionPage.Migration -> MigrationControls(bindings.migration)
            ExpansionPage.Sync -> {
                val openSharing = opener(ExpansionPanel.EncryptedSharing)
                SyncAndDevicesScreen(bindings.devices, bindings.deviceActions, onOpenEncryptedSharing = openSharing)
                bindings.syncControls?.invoke()
                if (openSharing == null && bindings.createEncryptedShare != null) {
                    ItemAction(Res.string.exp_envelope) { bindings.createEncryptedShare.invoke() }
                }
            }
            ExpansionPage.AdvancedSecurity -> {
                OutlinedButton(onClick = { context.push(com.passvault.core.navigation.HealthRoute.Health, token) }) {
                    Text(stringResource(Res.string.ui_open_password_health))
                }
                if (ExpansionPanel.ScheduledBackups !in bindings.panels && bindings.configureScheduledBackup != null) {
                    ItemAction(Res.string.item_schedule) { bindings.configureScheduledBackup.invoke() }
                }
                val items = koinInject<com.passvault.shared.di.VaultItemAccess>()
                TrashControls(items) {
                    context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
                }
                BulkControls {
                    context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
                }
                SharedAdvancedSecurity(bindings, ::opener)
            }
            ExpansionPage.DeveloperTools -> DeveloperToolsScreen(
                bindings.developer, bindings.developerActions,
                onOpenDevVaultProfiles = opener(ExpansionPanel.DeveloperVaultProfiles),
            )
        }
    }
    panel?.let { selected -> bindings.panels[selected]?.invoke { panel = null } }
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
    compareVaultHealth = compareVaultHealth ?: shared.compareVaultHealth,
    panels = shared.panels + panels,
)

private fun <T> chooseExpansionState(state: T, default: T, actions: Any?, fallback: T): T =
    if (actions != null || state != default) state else fallback
