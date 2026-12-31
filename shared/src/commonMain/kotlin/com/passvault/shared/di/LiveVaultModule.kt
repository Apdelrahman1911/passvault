package com.passvault.shared.di

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.PasswordGenerator
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.designsystem.theme.PassVaultTheme
import com.passvault.core.domain.provider.RevocationGenerationTracker
import com.passvault.core.domain.repository.AppSettingsStore
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.navigation.AppCommandDispatcher
import com.passvault.core.navigation.ExternalNavigationDispatcher
import com.passvault.core.otp.TotpService
import com.passvault.core.security.BiometricKeyStore
import com.passvault.core.security.BiometricPromptController
import com.passvault.core.security.ClipboardService
import com.passvault.core.security.VaultUiSecurityCoordinator
import com.passvault.feature.backup.BackupFileStore
import com.passvault.feature.credential.AttachmentFileStore
import com.passvault.shared.PassVaultApp
import com.passvault.shared.navigation.adapters.PlatformExpansionProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.KoinIsolatedContext
import org.koin.compose.koinInject
import org.koin.core.module.Module
import org.koin.core.scope.Scope
import org.koin.dsl.module

internal fun liveVaultModule(platformSlotModule: Module?) = module {
    single {
        val process = this
        val context = get<Any>()
        VaultSlotManager(
            bootstrap = { createSlotBootstrap(context, it) },
            catalogDirectory = { vaultCatalogDirectory(context) },
            crypto = get(),
            scope = get(),
            slotModules = { slot ->
                listOfNotNull(
                    AppModule.databaseModule, AppModule.repositoryModule, expansionModule,
                    AppModule.featureModule, platformSlotModule, slotServices(process, slot),
                )
            },
            clearSensitiveState = {
                process.get<VaultUiSecurityCoordinator>().clearEntrySensitiveStateForLock()
                process.get<ClipboardService>().clear()
            },
        )
    }
    single { createRevocationTracker(get()) }
    single<VaultRepository> { get<VaultSlotManager>().repository }
    single<com.passvault.core.database.repository.VaultSessionManager> { get<VaultSlotManager>().repository }
    single<AppDatabaseLifecycle> { AppDatabaseLifecycle(get<VaultSlotManager>()::close) }
}

private fun slotServices(process: Scope, slot: ActiveVaultSlot) = module {
    single { slot }
    forward<Any>(process)
    forward<CryptoEngine>(process)
    forward<RevocationGenerationTracker>(process)
    forward<PasswordGenerator>(process)
    forward<VaultKeyHierarchy>(process)
    forward<TotpService>(process)
    forward<AppCommandDispatcher>(process)
    forward<ExternalNavigationDispatcher>(process)
    forward<CoroutineScope>(process)
    forward<AppSettingsStore>(process)
    forward<ClipboardService>(process)
    forward<BiometricKeyStore>(process)
    forward<BiometricPromptController>(process)
    forward<AttachmentFileStore>(process)
    forward<BackupFileStore>(process)
    forward<VaultUiSecurityCoordinator>(process)
    if (process.getOrNull<PlatformExpansionProvider>() != null) forward<PlatformExpansionProvider>(process)
}

private inline fun <reified T : Any> Module.forward(process: Scope) {
    single<T> { process.get() }
}

/** The navigation host and its ViewModelStore have the same lifetime as their Room graph. */
@Composable
fun LivePassVaultApp() {
    val slots = koinInject<VaultSlotManager>()
    val slot by slots.active.collectAsState()
    val error by slots.startupFailed.collectAsState()
    val current = slot
    if (current != null) {
        key(current) {
            KoinIsolatedContext(current.application) { PassVaultApp() }
        }
    } else if (error) {
        val retry = androidx.compose.runtime.rememberCoroutineScope()
        PassVaultTheme(darkTheme = isSystemInDarkTheme()) {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                com.passvault.core.designsystem.components.ErrorState(
                    onAction = { retry.launch { slots.start() } },
                )
            }
        }
    } else {
        PassVaultTheme(darkTheme = isSystemInDarkTheme()) {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                com.passvault.core.designsystem.components.LoadingState()
            }
        }
    }
    androidx.compose.runtime.LaunchedEffect(slots) { slots.start() }
}

/** Resolve a platform request against the currently mounted graph once per authorization. */
fun org.koin.core.Koin.activeVaultGraph(): org.koin.core.Koin? {
    val manager = getOrNull<VaultSlotManager>() ?: return this
    return manager.activeKoin()
}

/** Returns the active vault storage handle (`"legacy"` for the default slot). */
fun org.koin.core.Koin.activeVaultHandle(): String =
    getOrNull<VaultSlotManager>()?.active?.value?.handle ?: LEGACY_VAULT_HANDLE

/** Ensure the active vault slot and repository are started and bound for cold-start services. */
suspend fun org.koin.core.Koin.ensureActiveVaultReady(): Boolean {
    val manager = getOrNull<VaultSlotManager>() ?: return true
    return manager.ensureStartedAndBound()
}
