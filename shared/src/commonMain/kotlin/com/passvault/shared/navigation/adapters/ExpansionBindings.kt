package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import com.passvault.feature.vault.presentation.VaultViewModel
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
)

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
    RegisterBackDisposition(context.backCoordinator, token, BackDisposition.PopNow)
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(onClick = { context.backCoordinator.requestBack() }) {
            Text(stringResource(Res.string.ui_go_back))
        }
        Text(stringResource(route.page.title), style = MaterialTheme.typography.headlineMedium)
        when (route.page) {
            ExpansionPage.Migration -> MigrationControls(bindings.migration)
            ExpansionPage.Sync -> {
                SyncAndDevicesScreen(bindings.devices, bindings.deviceActions)
                ItemAction(Res.string.exp_envelope, bindings.createEncryptedShare != null) {
                    requireNotNull(bindings.createEncryptedShare).invoke()
                }
            }
            ExpansionPage.AdvancedSecurity -> {
                OutlinedButton(onClick = { context.push(com.passvault.core.navigation.HealthRoute.Health, token) }) {
                    Text(stringResource(Res.string.ui_open_password_health))
                }
                ItemAction(Res.string.item_schedule, bindings.configureScheduledBackup != null) {
                    requireNotNull(bindings.configureScheduledBackup).invoke()
                }
                BulkControls {
                    context.vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
                }
                AdvancedSecurityScreen(bindings.security, bindings.securityAction) { VaultKdfControls() }
            }
            ExpansionPage.DeveloperTools -> DeveloperToolsScreen(bindings.developer, bindings.developerActions)
        }
    }
}
