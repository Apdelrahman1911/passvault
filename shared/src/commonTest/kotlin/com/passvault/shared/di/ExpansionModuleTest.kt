package com.passvault.shared.di

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.model.Folder
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.provider.RevocationGenerationTracker
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.interchange.ImportCoordinator
import com.passvault.core.interchange.StoredItem
import com.passvault.core.interchange.VaultImportTargetStore
import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.otp.StandardTotpService
import com.passvault.core.otp.TotpService
import com.passvault.core.passkeys.EncryptedVaultPasskeyStore
import com.passvault.core.passkeys.PasskeyService
import com.passvault.core.passkeys.PasskeyVaultStorage
import com.passvault.core.security.productivity.BulkOperation
import com.passvault.core.security.productivity.BulkOperationsCoordinator
import com.passvault.core.security.VaultUiSecurityCoordinator
import com.passvault.core.testing.fakes.FakeCryptoEngine
import com.passvault.core.testing.fakes.FakeVaultRepository
import kotlinx.coroutines.test.runTest
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

class ExpansionModuleTest {
    @Test
    fun lockedBindingsRejectEmptyReadsAndTransactionsBeforeOpeningRoom() = runTest {
        val app = koinApplication {
            modules(expansionModule, module {
                single<VaultRepository> { FakeVaultRepository() }
                single<CryptoEngine> { FakeCryptoEngine() }
                single<TotpService> { StandardTotpService() }
                single { VaultUiSecurityCoordinator() }
            })
        }
        try {
            val koin = app.koin
            assertFailsWith<IllegalStateException> {
                koin.get<BulkOperationsCoordinator>().apply(emptyMap(), BulkOperation.Trash) { _, _ -> }
            }
            val imports = koin.get<ImportCoordinator>()
            assertFailsWith<IllegalStateException> { imports.dryRun(ImportPlan(emptyList())) }
            assertFailsWith<IllegalStateException> { imports.commit(ImportPlan(emptyList())) }
            assertFailsWith<IllegalStateException> { koin.get<VaultImportTargetStore>().inventory() }
            val storage = koin.get<PasskeyVaultStorage>()
            var entered = false
            assertFailsWith<IllegalStateException> { storage.transaction { _, _ -> entered = true } }
            assertFalse(entered)
            assertFailsWith<IllegalStateException> { koin.get<EncryptedVaultPasskeyStore>().byRp("example.com") }
            koin.get<PasskeyService>()
            val generations = koin.get<RevocationGenerationTracker>()
            val generation = generations.generation
            koin.get<VaultUiSecurityCoordinator>().clearEntrySensitiveStateForLock()
            assertFailsWith<IllegalStateException> { generations.requireCurrent(generation) }
        } finally {
            app.close()
        }
    }

    @Test
    fun staleSessionStaysRevokedAfterUnlock() = runTest {
        val vault = FakeVaultRepository().apply { setupExistingVault() }
        val password = SensitiveText.from("test unlock password")
        try {
            val session = ExpansionSession(vault, vault.unlock(password).getOrThrow())
            session.requireCurrent()
            vault.lock().getOrThrow()
            vault.unlock(password).getOrThrow()
            assertFailsWith<IllegalStateException> { session.requireCurrent() }
        } finally { password.clear() }
    }

    @Test
    fun missingTwoFactorPolicyMatchesSignInHostsOnly() {
        assertTrue(isSensitiveAccount(setOf("example.com", "WWW.GITHUB.COM")))
        assertFalse(isSensitiveAccount(setOf("github.com.example.com", "github.io", "user.gitlab.com")))
    }

    @Test
    fun importUsesDestinationIdsAndKeepsLoginFields() {
        val parent = Folder(FolderId("a"), null, "Parent", null, 0, Instant.fromEpochMilliseconds(0))
        val child = parent.copy(id = FolderId("b"), parentId = parent.id, name = "Child")
        assertEquals("Parent/Child", destinationFolders(listOf(child, parent)).single { it.sourceId == "b" }.path)
        assertFails { destinationFolders(listOf(child, parent.copy(parentId = child.id))) }
        val source = InterchangeItem("title", urls = listOf("https://example.com"), username = "user",
            password = "secret", sourceItemId = "remote",
            customFields = listOf(InterchangeCustomField("PIN", "123", true)))
        val mapped = StoredItem("local", source).toVaultItem(StandardTotpService(), child.id)
        try {
            assertEquals("local", mapped.id.value)
            assertEquals(child.id, mapped.folder)
            val login = assertIs<ItemPayload.Login>(mapped.body)
            assertEquals("user", login.username?.toStringUnsafe())
            assertEquals("secret", login.password?.toStringUnsafe())
            assertTrue(mapped.fields.single { it.name == "PIN" }.isSecret)
        } finally { mapped.clearSensitiveValues() }
    }
}
