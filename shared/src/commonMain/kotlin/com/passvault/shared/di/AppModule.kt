package com.passvault.shared.di

import com.passvault.shared.navigation.GeneratedPasswordHandoff
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.LibsodiumCryptoEngine
import com.passvault.core.crypto.PasswordGenerator
import com.passvault.core.crypto.SecurePasswordGenerator
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.VaultDatabaseBootstrap
import com.passvault.core.database.attachment.AttachmentRepositoryImpl
import com.passvault.core.database.attachment.AttachmentLifecycleManager
import com.passvault.core.database.backup.VaultBackupService
import com.passvault.core.database.repository.CredentialRepositoryImpl
import com.passvault.core.database.repository.DefaultBiometricUnlockService
import com.passvault.core.database.repository.FolderRepositoryImpl
import com.passvault.core.database.repository.TagRepositoryImpl
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.repository.AttachmentRepository
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.core.domain.repository.CredentialTotpRepository
import com.passvault.core.domain.repository.FolderRepository
import com.passvault.core.domain.repository.TagRepository
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.navigation.AppCommandDispatcher
import com.passvault.core.navigation.ExternalNavigationDispatcher
import com.passvault.core.otp.StandardTotpService
import com.passvault.core.otp.TotpService
import com.passvault.core.security.BiometricUnlockService
import com.passvault.core.security.EntrySensitiveStateOwner
import com.passvault.core.security.VaultUiSecurityCoordinator
import com.passvault.feature.onboarding.presentation.OnboardingViewModel
import com.passvault.feature.unlock.presentation.UnlockViewModel
import com.passvault.feature.vault.presentation.VaultViewModel
import com.passvault.feature.vault.presentation.TwoFactorCodesViewModel
import com.passvault.feature.credential.presentation.CredentialViewModel
import com.passvault.feature.generator.presentation.GeneratorViewModel
import com.passvault.feature.settings.presentation.SettingsViewModel
import com.passvault.feature.backup.presentation.BackupGeneration
import com.passvault.feature.backup.presentation.BackupRestoreFreshness
import com.passvault.feature.backup.presentation.BackupViewModel
import kotlin.time.Instant
import com.passvault.core.security.breach.platformOfflineBreachPicker
import com.passvault.core.security.breach.platformBreachLookup
import com.passvault.feature.health.presentation.HealthViewModel
import com.passvault.shared.navigation.adapters.VaultHealthComparison
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.module.Module
import org.koin.core.definition.Definition
import org.koin.core.definition.KoinDefinition
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.koin.dsl.onClose

/**
 * Main application module providing all dependencies.
 */
object AppModule {

    fun getAllModules(platformModule: Module): List<Module> = listOf(
        platformModule,
        coreModule,
        databaseModule,
        repositoryModule,
        expansionModule,
        featureModule,
    )

    fun getLiveModules(platformModule: Module, slotModule: Module? = null): List<Module> =
        listOf(platformModule, coreModule, liveVaultModule(slotModule))

    /**
     * Core module with crypto and domain.
     */
    val coreModule = module {
        // Crypto
        single<CryptoEngine> { LibsodiumCryptoEngine() }
        single<PasswordGenerator> { SecurePasswordGenerator(get()) }
        single { VaultKeyHierarchy(get()) }
        single { AppCommandDispatcher() }
        single { ExternalNavigationDispatcher() }
        single { VaultUiSecurityCoordinator() }
        single<TotpService> { StandardTotpService() }

        // Coroutine scope for background operations
        single { CoroutineScope(SupervisorJob() + Dispatchers.Default) }
    }

    /**
     * Database module.
     */
    val databaseModule get() = module {
        // Database
        single { getOrNull<ActiveVaultSlot>()?.bootstrap ?: createDatabaseBootstrap(get()) }
        single<VaultDatabase> { get<VaultDatabaseBootstrap>().database() }
        single<AppDatabaseLifecycle> {
            val bootstrap = get<VaultDatabaseBootstrap>()
            AppDatabaseLifecycle { bootstrap.checkpointAndClose() }
        }
        single {
            val handle = getOrNull<ActiveVaultSlot>()?.handle
            if (handle == null) createAttachmentBlobStore(get()) else createSlotAttachmentBlobStore(get(), handle)
        }

        // DAOs
        single { get<VaultDatabase>().vaultMetadataDao() }
        single { get<VaultDatabase>().credentialDao() }
        single { get<VaultDatabase>().folderDao() }
        single { get<VaultDatabase>().tagDao() }
        single { get<VaultDatabase>().attachmentDao() }
        single { get<VaultDatabase>().passwordHistoryDao() }
        single { get<VaultDatabase>().vaultBackupDao() }
    }

    /**
     * Repository module.
     */
    val repositoryModule get() = module {
        // Publish only the interfaces. Keeping one interface-owned singleton
        // prevents consumers from bypassing AttachmentRepositoryImpl's mutex.
        single<AttachmentRepository> {
            AttachmentRepositoryImpl(
                attachmentDao = get(),
                credentialDao = get(),
                blobStore = get(),
                cryptoEngine = get(),
                sessionManager = get(),
            )
        }
        single<AttachmentLifecycleManager> { get<AttachmentRepository>() as AttachmentLifecycleManager }

        // Repositories
        single<CredentialRepositoryImpl> {
            CredentialRepositoryImpl(
                isSensitiveAccountWithHosts = { _, hosts -> isSensitiveAccount(hosts) },
                credentialDao = get(),
                folderDao = get(),
                tagDao = get(),
                attachmentDao = get(),
                passwordHistoryDao = get(),
                cryptoEngine = get(),
                sessionManager = get(),
                attachmentLifecycleManager = get(),
            )
        }
        single { com.passvault.core.database.item.VaultItemRepository(get(), get(), get(), get(), get()) }
        single { com.passvault.core.database.item.TemplateRepository(get(), get(), get()) }
        single { VaultItemAccess(get(), get(), get(), get(), get()) }
        single<CredentialRepository> { get<CredentialRepositoryImpl>() }
        single<CredentialTotpRepository> { get<CredentialRepositoryImpl>() }

        single<FolderRepository> { get<FolderRepositoryImpl>() }
        single {
            FolderRepositoryImpl(
                folderDao = get(),
                cryptoEngine = get(),
                sessionManager = get(),
            )
        }

        single<TagRepository> { get<TagRepositoryImpl>() }
        single {
            TagRepositoryImpl(
                tagDao = get(),
                cryptoEngine = get(),
                sessionManager = get(),
            )
        }

        single<VaultRepositoryImpl> {
            VaultRepositoryImpl(
                vaultMetadataDao = get(),
                cryptoEngine = get(),
                keyHierarchy = get(),
                biometricPromptController = get(),
            ).also { getOrNull<ActiveVaultSlot>()?.observe(it) }
        }
        single<com.passvault.core.domain.repository.VaultKdfConfiguration> { get<VaultRepositoryImpl>() }
        single<VaultRepository> { get<VaultRepositoryImpl>() }
        single<VaultSessionManager> {
            get<VaultRepositoryImpl>()
        }
        single<BiometricUnlockService> {
            DefaultBiometricUnlockService(
                vaultRepository = get(),
                sessionManager = get(),
                keyStore = get(),
                cryptoEngine = get(),
            )
        }
        single {
            VaultBackupService(
                backupDao = get(),
                database = get(),
                cryptoEngine = get(),
                vaultRepository = get(),
                sessionManager = get(),
                biometricKeyStore = get(),
                attachmentBlobStore = get(),
                attachmentLifecycleManager = get(),
            )
        }
    }

    /**
     * Feature module with ViewModels.
     */
    val featureModule get() = module {
        // Onboarding
        single { OnboardingViewModel(get()) } onClose { it?.retire { clearForLock() } }

        // Unlock
        single { UnlockViewModel(get(), get()) } onClose { it?.retire { clearForLock() } }

        // App/session-scoped roots. These owners coordinate secure teardown
        // across every navigation entry and intentionally outlive one screen.
        single {
            val items = get<VaultItemAccess>()
            VaultViewModel(
                get(), get(), get(), updateTypedFavorite = items::updateFavorite, typedItems = items::typedItems,
            )
        } onClose { it?.retire { clearForLock() } }
        single { SettingsViewModel(get(), get(), get()) } onClose { it?.retire { clearForLock() } }
        single {
            val backups = get<VaultBackupService>()
            BackupViewModel(get(), backups, get()) { inspection ->
                val vault = inspection.vaultId
                BackupRestoreFreshness(
                    inspection.exportedAtEpochMs?.let(Instant::fromEpochMilliseconds),
                    vault?.let { id -> inspection.backupGeneration?.let { BackupGeneration(id, it) } },
                    vault?.let { id -> backups.localVaultGeneration(id)?.let { BackupGeneration(id, it) } },
                )
            }
        } onClose { it?.retire { clearForLock() } }

        // Navigation-entry-scoped state. Nav3's ViewModelStore decorator owns
        // these instances, so a popped entry cannot retain sensitive UI state.
        lockSensitiveViewModel { TwoFactorCodesViewModel(get(), get()) }
        lockSensitiveViewModel {
            CredentialViewModel(
                credentialRepository = ExpiryPreservingCredentialRepository(get()),
                tagRepository = get(),
                folderRepository = get(),
                passwordGenerator = get(),
                totpService = get(),
                attachmentRepository = get(),
                attachmentFileStore = get(),
                moveToTrash = get<VaultItemAccess>()::trash,
            )
        }

        single { RegisteredPasswordHandoff(get()) } onClose { it?.close() }
        single { get<RegisteredPasswordHandoff>().handoff }
        // Generator
        lockSensitiveViewModel { GeneratorViewModel(get()) }
        lockSensitiveViewModel { parameters ->
            val catalog = getOrNull<ActiveVaultSlot>()?.currentCatalogSession()
            val comparison = parameters.getOrNull<VaultHealthComparison>()?.load
                ?: catalog?.let { it::compareVaultHealth }
            lateinit var health: HealthViewModel
            health = HealthViewModel(
                get(),
                breachSource = platformBreachLookup(),
                offlinePicker = platformOfflineBreachPicker(),
                compareVaultHealth = comparison?.let { compare ->
                    {
                        val state = health.state.value
                        if (state.lastScanAt != null) catalog?.recordHealth(state.overallScore, state.totalAnalyzed)
                        compare()
                    }
                },
            )
            health
        }
    }
}

private inline fun <reified T> Module.lockSensitiveViewModel(
    noinline definition: Definition<T>,
): KoinDefinition<T> where T : ViewModel, T : EntrySensitiveStateOwner = viewModel {
    definition(this, it).attachToLockSensitiveStateRegistry(get())
}

internal fun <T> T.attachToLockSensitiveStateRegistry(
    coordinator: VaultUiSecurityCoordinator,
): T where T : ViewModel, T : EntrySensitiveStateOwner {
    addCloseable(coordinator.registerEntrySensitiveState(this))
    return this
}

private fun <T : ViewModel> T.retire(clear: T.() -> Unit) {
    viewModelScope.cancel()
    clear()
}


private class RegisteredPasswordHandoff(coordinator: VaultUiSecurityCoordinator) {
    val handoff = GeneratedPasswordHandoff()
    private val registration = coordinator.registerEntrySensitiveState(handoff)

    fun close() {
        registration.close()
        handoff.clearForLock()
    }
}
