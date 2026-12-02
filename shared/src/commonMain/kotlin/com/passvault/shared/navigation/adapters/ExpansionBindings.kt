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
import com.passvault.feature.backup.ui.MigrationActions
import com.passvault.feature.settings.ui.DeveloperActions
import com.passvault.feature.settings.ui.SecurityCommand
import com.passvault.feature.settings.ui.SyncDeviceActions
import androidx.compose.runtime.remember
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
import com.passvault.feature.backup.ui.MigrationWizardScreen
import com.passvault.feature.backup.ui.MigrationWizard
import com.passvault.feature.settings.ui.SyncAndDevicesScreen
import com.passvault.feature.settings.ui.SyncDeviceState
import com.passvault.feature.settings.ui.AdvancedSecurityScreen
import com.passvault.feature.settings.ui.AdvancedSecurityState
import com.passvault.feature.settings.ui.DeveloperToolsScreen
import com.passvault.feature.settings.ui.DeveloperState

/** Provide the current unlocked session's capabilities at the authenticated navigation host. */
internal data class ExpansionBindings(
    val migration: MigrationActions? = null,
    val devices: SyncDeviceState = SyncDeviceState(),
    val deviceActions: SyncDeviceActions? = null,
    val security: AdvancedSecurityState = AdvancedSecurityState(),
    val securityAction: ((SecurityCommand) -> Unit)? = null,
    val developer: DeveloperState = DeveloperState(),
    val developerActions: DeveloperActions? = null,
)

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
            ExpansionPage.Migration -> MigrationWizardScreen(remember(bindings.migration) {
                MigrationWizard(bindings.migration)
            })
            ExpansionPage.Sync -> SyncAndDevicesScreen(bindings.devices, bindings.deviceActions)
            ExpansionPage.AdvancedSecurity -> AdvancedSecurityScreen(bindings.security, bindings.securityAction)
            ExpansionPage.DeveloperTools -> DeveloperToolsScreen(bindings.developer, bindings.developerActions)
        }
    }
}
