package com.passvault.shared.di

import com.passvault.core.database.VaultDatabase
import com.passvault.shared.expansion.ExpansionContext
import okio.ByteString.Companion.encodeUtf8
import com.passvault.core.database.attachment.AttachmentRepositoryImpl
import com.passvault.core.database.repository.RoomImportBatchBackend
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.repository.AttachmentRepository
import com.passvault.core.database.repository.RoomPasskeyVaultBackend
import com.passvault.core.domain.provider.RevocationGenerationTracker
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.interchange.ImportCoordinator
import com.passvault.core.interchange.VaultImportRepository
import com.passvault.core.interchange.VaultImportTargetStore
import com.passvault.core.passkeys.EncryptedVaultPasskeyStore
import com.passvault.core.passkeys.PasskeyService
import com.passvault.core.passkeys.PasskeyStore
import com.passvault.core.passkeys.PasskeyVaultStorage
import com.passvault.core.security.productivity.BulkOperationsCoordinator
import com.passvault.core.security.EntrySensitiveStateOwner
import com.passvault.core.security.VaultUiSecurityCoordinator
import kotlinx.coroutines.runBlocking
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module

internal val expansionModule get() = module {
    single {
        val fallback = get<DefaultExpansionProvider>()
        com.passvault.shared.navigation.adapters.ExpansionServices(getOrNull(), fallback)
    }
    factory {
        val vault = get<VaultRepository>()
        ExpansionSession(vault, runBlocking { vault.unlockedSessionId() })
    }
    factory { parameters ->
        val selection = parameters.getOrNull<BulkSelection>() ?: BulkSelection(get(), emptyMap())
        BulkOperationsCoordinator(RoomBulkStore(selection, inject()))
    }
    factory { parameters ->
        val session = parameters.getOrNull<ExpansionSession>() ?: get<ExpansionSession>()
        TypedAttachmentFiles(get(), get(), get(), session)
    }
    single {
        val scope = this
        val vault = get<VaultRepository>()
        DefaultExpansionProvider(
            vault = vault,
            createFile = { session, title, folder, expiry ->
                scope.get<TypedAttachmentFiles> { parametersOf(session) }.create(title, folder, expiry)
            },
            rotate = { current, replacement ->
                val activeSlot = scope.getOrNull<ActiveVaultSlot>()
                if (activeSlot != null) {
                    activeSlot.rotateCurrentCompromisedSlots(current, replacement)
                } else {
                    scope.get<VaultRepositoryImpl>().rotateMasterKeyAndPassword(
                        current, replacement, scope.get<VaultDatabase>(),
                        scope.get<AttachmentRepository>() as AttachmentRepositoryImpl,
                    ).getOrThrow()
                }
            },
            purgeTrash = { scope.get<VaultItemAccess>().purgeExpiredTrash() },
            catalogSession = getOrNull<ActiveVaultSlot>()?.let { slot -> slot::catalogSession },
            live = { session ->
                val vaultId = vault.getMetadata().getOrThrow().id.value
                val directory = vaultCatalogDirectory(scope.get()) / "expansion" / vaultId.encodeUtf8().sha256().hex()
                val keys = scope.get<com.passvault.core.database.repository.VaultSessionManager>()
                val context = ExpansionContext.open(vaultId, directory, scope.get(), scope.get(), session, keys)
                LiveExpansionServices(context, scope.get(), scope.get(), scope.get(), scope.get(), keys)
            },
        )
    }
    factory { MigrationFiles(get(), get(), get(), get(), get(), get(), get()) }
    single { RoomImportBatchBackend(get(), get(), get(), get(), get()) }
    factory<VaultImportRepository> { RoomImportRepository(inject(), get(), get()) }
    factory { VaultImportTargetStore(get()) }
    factory { ImportCoordinator(get<VaultImportTargetStore>()) }

    single { RoomPasskeyVaultBackend(get(), get()) }
    factory<PasskeyVaultStorage> { RoomPasskeyStorage(inject(), get()) }
    factory { EncryptedVaultPasskeyStore(get(), get()) }
    factory<PasskeyStore> { get<EncryptedVaultPasskeyStore>() }
    single { createRevocationTracker(get()) }
    factory { PasskeyService(get<EncryptedVaultPasskeyStore>(), get()) }
}

internal fun createRevocationTracker(coordinator: VaultUiSecurityCoordinator) =
    RevocationGenerationTracker().also { generations ->
        coordinator.registerEntrySensitiveState(object : EntrySensitiveStateOwner {
            override fun clearForLock() = generations.revoke()
        })
    }

// Exact sign-in hosts for email, identity, financial and developer accounts. Tenant-controlled
// subdomains are deliberately excluded.
private val sensitiveSignInHosts = setOf(
    "accounts.google.com", "appleid.apple.com", "account.apple.com", "icloud.com",
    "login.live.com", "login.microsoftonline.com", "account.microsoft.com", "login.yahoo.com",
    "account.proton.me", "github.com", "gitlab.com", "paypal.com", "signin.aws.amazon.com",
)

internal fun isSensitiveAccount(hosts: Set<String>): Boolean =
    hosts.any { it.lowercase().removeSuffix(".").removePrefix("www.") in sensitiveSignInHosts }
