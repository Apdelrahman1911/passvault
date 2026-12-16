package com.passvault.shared.navigation

import com.passvault.core.navigation.AuthRoute
import com.passvault.core.navigation.BackupRoute
import com.passvault.core.navigation.ExpansionPage
import com.passvault.core.navigation.GeneratorRoute
import com.passvault.core.navigation.HealthRoute
import com.passvault.core.navigation.NavigationRoot
import com.passvault.core.navigation.SettingsRoute
import com.passvault.core.navigation.TwoFactorRoute
import com.passvault.core.navigation.VaultRoute
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BottomDockVisibilityTest {
    @Test
    fun `bottom navigation dock is visible only on main top-level root routes`() {
        listOf(
            VaultRoute.Vault,
            GeneratorRoute.Generator,
            TwoFactorRoute.Codes,
            SettingsRoute.Settings,
        ).forEach { route ->
            assertTrue(
                shouldShowBottomNavigationDock(NavigationRoot.MAIN, route),
                "Expected bottom dock on $route",
            )
            assertFalse(
                shouldShowBottomNavigationDock(NavigationRoot.AUTHENTICATION, route),
                "Expected no bottom dock during authentication for $route",
            )
        }
    }

    @Test
    fun `bottom navigation dock is hidden on every sub-screen across the app`() {
        listOf(
            AuthRoute.Onboarding,
            AuthRoute.CreatePassword,
            AuthRoute.ConfirmPassword,
            AuthRoute.SecurityExplanation,
            AuthRoute.Unlock,
            VaultRoute.CredentialCreate(),
            VaultRoute.CredentialDetail("id-1"),
            VaultRoute.CredentialEdit("id-1"),
            HealthRoute.Health,
            SettingsRoute.Security,
            SettingsRoute.Appearance,
            SettingsRoute.Data,
            SettingsRoute.Expansion(ExpansionPage.AdvancedSecurity),
            SettingsRoute.Expansion(ExpansionPage.Migration),
            SettingsRoute.Expansion(ExpansionPage.Sync),
            SettingsRoute.Expansion(ExpansionPage.DeveloperTools),
            BackupRoute.Backup,
            BackupRoute.Import,
            BackupRoute.Export,
        ).forEach { route ->
            assertFalse(
                shouldShowBottomNavigationDock(NavigationRoot.MAIN, route),
                "Expected bottom dock hidden on sub-screen $route",
            )
        }
        assertFalse(shouldShowBottomNavigationDock(NavigationRoot.MAIN, null))
    }
}
