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

internal suspend fun VaultSlotManager.verifyCrossSlotCompromiseRotation(): CrossSlotRotationReport {
    val sharedCompromised = SensitiveText.from("Shared-Compromised-Password!71")
    val replacement = SensitiveText.from("Fresh-Rotated-Password!93")
    val distinctPassword = SensitiveText.from("Separate-Vault-Password!59")
    val primaryCred = TestData.credential(title = "Primary rotated item")
    val siblingCred = TestData.credential(title = "Shared sibling rotated item")
    val separateCred = TestData.credential(title = "Separate isolated item")
    return try {
        var primary = startVerified()
        primary.repository.create(sharedCompromised).getOrThrow()
        var primarySession = primary.unlock(sharedCompromised)
        primary.credentials.save(primaryCred).getOrThrow()

        var sharedSiblingId = ""
        var distinctSiblingId = ""
        primarySession.access { catalog ->
            sharedSiblingId = catalog.create(
                "SharedSibling", sharedCompromised, VaultSecurityMode.INDEPENDENT_PASSWORD,
            ).id
            distinctSiblingId = catalog.create(
                "DistinctSibling", distinctPassword, VaultSecurityMode.INDEPENDENT_PASSWORD,
            ).id
        }

        primarySession.transition { it.switch(sharedSiblingId) }
        val sharedSlot = startVerified()
        val sharedSession = sharedSlot.unlock(sharedCompromised)
        sharedSlot.credentials.save(siblingCred).getOrThrow()

        sharedSession.transition { it.switch(distinctSiblingId) }
        val distinctSlot = startVerified()
        val distinctSession = distinctSlot.unlock(distinctPassword)
        distinctSlot.credentials.save(separateCred).getOrThrow()

        distinctSession.transition { it.switch(LEGACY_VAULT_HANDLE) }
        primary = startVerified()
        val sessionId = primary.repository.unlock(sharedCompromised).getOrThrow()

        val report = rotateCompromisedSlots(primary.slot, sessionId, sharedCompromised, replacement)
        assertEquals(setOf(LEGACY_VAULT_HANDLE, sharedSiblingId), report.rotatedSlotIds.toSet())
        assertEquals(listOf(distinctSiblingId), report.separatePasswordSlotIds)
        assertEquals(3, report.totalSlots)

        // Old password must fail on primary; new password unlocks with primary credential intact.
        primary.repository.lock().getOrThrow()
        assertTrue(primary.repository.unlock(sharedCompromised).isFailure)
        primarySession = primary.unlock(replacement)
        assertEquals(listOf(primaryCred.id), primary.credentials.getAllSummaries().getOrThrow().map { it.id })

        primarySession = verifyPostRotationCatalogBindings(
            primarySession, sharedSiblingId, sharedCompromised, replacement,
        )

        // Verify shared sibling rotated and distinct sibling stayed isolated.
        verifyPostRotationSiblingStates(
            primarySession, sharedSiblingId, distinctSiblingId,
            sharedCompromised, replacement, distinctPassword, siblingCred.id, separateCred.id,
        )
        report
    } finally {
        sharedCompromised.clear()
        replacement.clear()
        distinctPassword.clear()
        primaryCred.clearSensitiveValues()
        siblingCred.clearSensitiveValues()
        separateCred.clearSensitiveValues()
    }
}

private suspend fun VaultSlotManager.verifyPostRotationCatalogBindings(
    primarySession: LiveCatalogSession,
    sharedSiblingId: String,
    sharedCompromised: SensitiveText,
    replacement: SensitiveText,
): LiveCatalogSession {
    var postRotationSharedId = ""
    primarySession.access { catalog ->
        catalog.verifyPassword(LEGACY_VAULT_HANDLE, replacement)
        assertFails { catalog.verifyPassword(LEGACY_VAULT_HANDLE, sharedCompromised) }
        catalog.verifyPassword(sharedSiblingId, replacement)
        assertFails { catalog.verifyPassword(sharedSiblingId, sharedCompromised) }
        postRotationSharedId = catalog.create(
            "PostRotationShared", replacement, VaultSecurityMode.SHARED_PASSWORD,
        ).id
    }
    primarySession.transition { it.deleteWithWipe(postRotationSharedId, replacement) }
    return startVerified().unlock(replacement)
}

private suspend fun VaultSlotManager.verifyPostRotationSiblingStates(
    primarySession: LiveCatalogSession,
    sharedSiblingId: String,
    distinctSiblingId: String,
    sharedCompromised: SensitiveText,
    replacement: SensitiveText,
    distinctPassword: SensitiveText,
    siblingCredId: com.passvault.core.domain.model.CredentialId,
    separateCredId: com.passvault.core.domain.model.CredentialId,
) {
    primarySession.transition { it.switch(sharedSiblingId) }
    val rotatedSibling = startVerified()
    assertTrue(rotatedSibling.repository.unlock(sharedCompromised).isFailure)
    val rotatedSiblingSession = rotatedSibling.unlock(replacement)
    assertEquals(listOf(siblingCredId), rotatedSibling.credentials.getAllSummaries().getOrThrow().map { it.id })

    rotatedSiblingSession.transition { it.switch(distinctSiblingId) }
    val untouched = startVerified()
    assertTrue(untouched.repository.unlock(replacement).isFailure)
    untouched.unlock(distinctPassword)
    assertEquals(listOf(separateCredId), untouched.credentials.getAllSummaries().getOrThrow().map { it.id })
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
