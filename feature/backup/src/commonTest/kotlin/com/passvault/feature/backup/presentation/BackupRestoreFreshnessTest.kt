package com.passvault.feature.backup.presentation

import kotlin.test.Test
import kotlin.test.assertEquals

class BackupRestoreFreshnessTest {
    @Test
    fun onlyAnAuthenticatedGenerationInTheSameLineageCanEstablishFreshness() {
        val archived = BackupGeneration("same-vault", 2)
        val snapshot = BackupRestoreFreshness(authenticatedGeneration = archived)
        assertEquals(BackupRestoreFreshness.Status.UNKNOWN, snapshot.status)
        assertEquals(
            BackupRestoreFreshness.Status.UNKNOWN,
            snapshot.copy(currentGeneration = BackupGeneration("different-vault", 1)).status,
        )
        assertEquals(
            BackupRestoreFreshness.Status.OLDER,
            snapshot.copy(currentGeneration = archived.copy(value = 3)).status,
        )
        assertEquals(
            BackupRestoreFreshness.Status.CURRENT_OR_NEWER,
            snapshot.copy(currentGeneration = archived).status,
        )
        assertEquals(
            BackupRestoreFreshness.Status.UNKNOWN,
            BackupRestoreFreshness(currentGeneration = archived).status,
        )
    }
}
