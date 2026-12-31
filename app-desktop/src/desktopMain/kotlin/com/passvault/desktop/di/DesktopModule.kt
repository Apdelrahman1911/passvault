package com.passvault.desktop.di

import com.passvault.core.devtools.AuditTrail
import com.passvault.core.devtools.FileAuditTrail
import com.passvault.core.passkeys.EncryptedVaultPasskeyStore
import com.passvault.core.security.ClipboardService
import com.passvault.core.security.BiometricKeyStore
import com.passvault.core.security.BiometricPromptController
import com.passvault.core.domain.repository.AppSettingsStore
import com.passvault.desktop.security.DesktopClipboardService
import com.passvault.desktop.security.DesktopWindowProtection
import com.passvault.desktop.security.biometric.DesktopBiometricHost
import com.passvault.desktop.security.biometric.DesktopBiometricRuntime
import com.passvault.desktop.backup.DesktopBackupFileStore
import com.passvault.desktop.attachment.DesktopAttachmentFileStore
import com.passvault.desktop.settings.DesktopAppSettingsStore
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.desktop.DesktopDeveloperToolsHost
import com.passvault.desktop.DesktopExpansionProvider
import com.passvault.desktop.DesktopMcpAccessController
import com.passvault.desktop.DesktopVaultOperations
import com.passvault.desktop.provider.DesktopBrokerSecrets
import com.passvault.desktop.provider.DesktopBrokerSessions
import com.passvault.desktop.provider.DesktopBrowserProvider
import com.passvault.desktop.security.createOrHardenPrivateDesktopDirectory
import com.passvault.desktop.AppInfo
import com.passvault.desktop.tray.DesktopSystemTray
import com.passvault.feature.backup.BackupFileStore
import com.passvault.feature.credential.AttachmentFileStore
import com.passvault.provider.ProviderPort
import com.passvault.provider.providerModule
import com.passvault.shared.di.activeVaultGraph
import com.passvault.shared.navigation.adapters.PlatformExpansionProvider
import org.koin.dsl.module
import java.nio.file.Path
import java.util.prefs.Preferences
import javax.crypto.spec.SecretKeySpec

/**
 * Desktop-specific dependency injection module.
 * Provides platform-specific implementations of security and UI services.
 */
val desktopModule get() = desktopServices(live = false)
internal val desktopLiveModule get() = desktopServices(live = true)

internal val desktopSlotModule = module {
    includes(providerModule)
    single { DesktopVaultOperations(get(), get(), get(), get(), get()) }
}

private fun desktopServices(live: Boolean) = module {
    if (!live) includes(desktopSlotModule)
    single {
        val audit = inject<AuditTrail>()
        DesktopDeveloperToolsHost(get<VaultRepository>().getSessionState(), get()) { audit.value }
    }
    single<AuditTrail> { desktopAuditTrail() }
    single {
        val process = getKoin()
        DesktopMcpAccessController({ process }, { process.activeVaultGraph() }, { process.get() }, get())
    }
    single {
        val process = getKoin()
        DesktopExpansionProvider(get(), {
            process.activeVaultGraph()?.let { it.get<VaultRepository>() to it.get<DesktopVaultOperations>() }
        }, get()) {
            process.get<AuditTrail>() as FileAuditTrail
        }
    }
    single<PlatformExpansionProvider> { get<DesktopExpansionProvider>() }
    single {
        val process = getKoin()
        DesktopBrokerSessions({ process.activeVaultGraph()?.getOrNull<ProviderPort>() }) {
            val graph = process.activeVaultGraph()
            val primary = graph?.getOrNull<ProviderPort>()
            graph?.getAll<ProviderPort>().orEmpty().filter { it !== primary }
        }
    }
    single {
        val process = getKoin()
        DesktopBrowserProvider(
            get(), get(), get(), get(), get(),
            {
                checkNotNull(process.activeVaultGraph()).let { graph ->
                    graph.get<EncryptedVaultPasskeyStore>() to graph.get()
                }
            },
        )
    }

    // Shared database creation accepts an opaque platform value.
    single<Any> { Unit }

    // Security services - Desktop implementations
    single<ClipboardService> { DesktopClipboardService(scope = get()) }
    single { DesktopBiometricRuntime.create() }
    single<BiometricKeyStore> { get<DesktopBiometricRuntime>().keyStore }
    single<DesktopBiometricHost> { get<DesktopBiometricRuntime>().host }
    single<BiometricPromptController> { get<DesktopBiometricHost>() }
    single { DesktopWindowProtection() }

    // Desktop-specific services
    single { DesktopSystemTray() }

    // Preferences for desktop settings persistence
    single { Preferences.userNodeForPackage(AppInfo::class.java) }
    single<AppSettingsStore> { DesktopAppSettingsStore(get()) }
    single<BackupFileStore> { DesktopBackupFileStore() }
    single { DesktopAttachmentFileStore(vaultRepository = get(), cleanupScope = get()) }
    single<AttachmentFileStore> { get<DesktopAttachmentFileStore>() }
}

private fun desktopAuditTrail(): FileAuditTrail {
    val directory = createOrHardenPrivateDesktopDirectory(Path.of(System.getProperty("user.home"), ".passvault"))
    val key = DesktopBrokerSecrets.auditKey()
    return try {
        FileAuditTrail(directory.resolve("local-api-audit.jsonl"), SecretKeySpec(key, "HmacSHA256"))
    } finally {
        key.fill(0)
    }
}
