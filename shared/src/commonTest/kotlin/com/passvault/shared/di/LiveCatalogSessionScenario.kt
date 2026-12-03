package com.passvault.shared.di

import com.passvault.core.database.VaultDatabaseBootstrapResult
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.core.domain.vault.VaultSecurityMode
import com.passvault.core.testing.TestData
import com.passvault.feature.health.presentation.VaultHealthSummary
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Exercises the shared session and repositories against the platform test's real Room files. */
internal suspend fun VaultSlotManager.verifyCatalogIsolation(): String {
    val primaryPassword = SensitiveText.from("Independent-Primary-Password!29")
    val secondaryPassword = SensitiveText.from("Independent-Secondary-Password!43")
    val credential = TestData.credential(title = "Primary vault only")
    return try {
        var primary = startVerified()
        primary.repository.create(primaryPassword).getOrThrow()
        val primarySession = primary.unlock(primaryPassword)
        primary.credentials.save(credential).getOrThrow()
        primarySession.recordHealth(score = 72, count = 1)

        var secondaryHandle = ""
        primarySession.access { catalog ->
            secondaryHandle = catalog.create(
                "Secondary", secondaryPassword, VaultSecurityMode.INDEPENDENT_PASSWORD,
            ).id
            catalog.rename(secondaryHandle, "Personal")
        }
        primarySession.transition { it.switch(secondaryHandle) }
        assertIs<VaultSessionState.Locked>(repository.getSessionState().value)
        assertFails { primarySession.access { it.list() } }
        assertFails { primary.repository.unlock(primaryPassword).getOrThrow() }

        val secondary = startVerified()
        assertTrue(secondary.repository.unlock(primaryPassword).isFailure)
        val secondarySession = secondary.unlock(secondaryPassword)
        assertTrue(secondary.credentials.getAllSummaries().getOrThrow().isEmpty())
        secondarySession.recordHealth(score = 0, count = 0)
        assertEquals(
            listOf(VaultHealthSummary("Default", 72, 1), VaultHealthSummary("Personal", 0, 0)),
            secondarySession.compareVaultHealth(),
        )
        secondarySession.transition { it.switch(LEGACY_VAULT_HANDLE) }
        primary = startVerified()
        val rebound = primary.unlock(primaryPassword)
        assertEquals(listOf(credential.id), primary.credentials.getAllSummaries().getOrThrow().map { it.id })
        assertFails { rebound.transition { it.deleteWithWipe(secondaryHandle, primaryPassword) } }
        primary = startVerified()
        primary.unlock(primaryPassword).transition { it.deleteWithWipe(secondaryHandle, secondaryPassword) }
        primary = startVerified()
        primary.unlock(primaryPassword).access {
            assertEquals(listOf(LEGACY_VAULT_HANDLE), it.list().map { entry -> entry.id })
        }
        secondaryHandle
    } finally {
        primaryPassword.clear()
        secondaryPassword.clear()
        credential.clearSensitiveValues()
    }
}

private suspend fun VaultSlotManager.startVerified(): OpenSlot {
    start()
    val slot = assertNotNull(active.value)
    assertEquals(VaultDatabaseBootstrapResult.Ready, slot.bootstrap.openAndVerify())
    return OpenSlot(slot, slot.application.koin.get(), slot.application.koin.get())
}

private class OpenSlot(
    val slot: ActiveVaultSlot,
    val repository: VaultRepositoryImpl,
    val credentials: CredentialRepository,
) {
    suspend fun unlock(password: SensitiveText) = slot.catalogSession(repository.unlock(password).getOrThrow())
}
