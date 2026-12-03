package com.passvault.core.navigation

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SceneStrategiesTest {
    private val publicRoutes = setOf<PassVaultRoute>(
        AuthRoute.Onboarding,
        AuthRoute.CreatePassword,
        AuthRoute.ConfirmPassword,
        AuthRoute.SecurityExplanation,
        AuthRoute.Unlock,
    )

    @Test
    fun `authentication routes remain available while locked`() {
        publicRoutes.forEach { route ->
            assertFalse(route.requiresUnlockedVault(), route.toString())
        }
    }

    @Test
    fun `application routes require an unlocked vault`() {
        val routes = passVaultRouteExamples.filterNot { it in publicRoutes } +
            ExpansionPage.entries.map { SettingsRoute.Expansion(it) }

        routes.forEach { route ->
            assertTrue(route.requiresUnlockedVault(), route.toString())
        }
    }
}
