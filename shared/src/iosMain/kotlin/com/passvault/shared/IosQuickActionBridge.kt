package com.passvault.shared

import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.domain.repository.lockWithBoundedRetry
import com.passvault.core.navigation.ExternalNavigationDispatcher
import com.passvault.core.navigation.ExternalNavigationSource
import com.passvault.core.navigation.RawExternalNavigationInput
import org.koin.mp.KoinPlatform

/** Foreground application only. Call after the protected runtime has started. */
class IosQuickActionBridge {
    @Throws(Exception::class)
    suspend fun perform(action: String, deliveryId: String) {
        val koin = checkNotNull(KoinPlatform.getKoinOrNull()) { "Vault runtime unavailable" }
        when (action) {
            "lock" -> check(koin.get<VaultRepository>().lockWithBoundedRetry()) { "Lock unavailable" }
            "search", "generator" -> {
                koin.get<ExternalNavigationDispatcher>().submit(
                    RawExternalNavigationInput(deliveryId, ExternalNavigationSource.PLATFORM_INTENT, listOf(action)),
                )
            }
            else -> error("Unknown shortcut")
        }
    }
}
