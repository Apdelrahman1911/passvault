package com.passvault.shared.navigation.adapters

import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.testing.fakes.FakeVaultRepository
import com.passvault.shared.di.DefaultExpansionProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame


class ExpansionBindingsTest {
    @Test
    fun defaultCapabilitiesRejectCredentialsAfterSessionChanges() = runTest {
        val vault = FakeVaultRepository().apply { setupExistingVault() }
        val password = SensitiveText.from("test unlock password")
        var fileStarted = false
        var rotationStarted = false
        val provider = DefaultExpansionProvider(
            vault,
            { _, _, _, _ -> fileStarted = true; null },
            { _, _ -> rotationStarted = true },
            {},
        )
        try {
            val id = vault.unlock(password).getOrThrow()
            val bindings = provider.observe(id).first()
            assertNotNull(bindings.createEncryptedFile)
            assertNotNull(bindings.rotateVaultKey)
            vault.lock().getOrThrow()
            vault.unlock(password).getOrThrow()
            assertFailsWith<IllegalStateException> { bindings.createEncryptedFile.invoke("item", null, null) }
            assertFailsWith<IllegalStateException> { bindings.rotateVaultKey.invoke(password, password) }
            assertFalse(fileStarted)
            assertFalse(rotationStarted)
        } finally {
            password.clear()
        }
    }

    @Test
    fun platformActionsRetainOwnershipWhenFallbackIsPresent() {
        val launch: suspend () -> Unit = {}
        val external = ExpansionBindings(createEncryptedShare = launch)
        val file = ExpansionBindings(createEncryptedFile = { _, _, _ -> null })
        val merged = external.withSharedFallback(file)
        assertSame(launch, merged.createEncryptedShare)
        assertSame(file.createEncryptedFile, merged.createEncryptedFile)
    }

    @Test
    fun lockedCatalogDoesNotStartPlatformObservation() = runTest {
        var observed = false
        val platform = PlatformExpansionProvider { observed = true; error("locked observation") }
        val services = ExpansionServices(platform, platform)
        assertNull(services.observe(VaultSessionState.Locked()).first().catalog)
        assertFalse(observed)
    }
}
