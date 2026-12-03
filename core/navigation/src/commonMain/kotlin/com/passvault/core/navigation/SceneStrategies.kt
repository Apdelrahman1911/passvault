package com.passvault.core.navigation

/**
 * Returns whether this route may only be displayed while a vault session is
 * unlocked. Keeping the policy beside the route hierarchy prevents a new
 * route from accidentally bypassing the lock-to-authentication redirect.
 */
fun PassVaultRoute.requiresUnlockedVault(): Boolean = when (this) {
    AuthRoute.Onboarding,
    AuthRoute.CreatePassword,
    AuthRoute.ConfirmPassword,
    AuthRoute.SecurityExplanation,
    AuthRoute.Unlock -> false
    else -> true
}
