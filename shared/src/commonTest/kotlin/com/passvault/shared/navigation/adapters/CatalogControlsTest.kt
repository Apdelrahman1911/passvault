package com.passvault.shared.navigation.adapters

import com.passvault.core.database.multivault.VaultCatalogRepository
import com.passvault.core.domain.model.SensitiveText
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CatalogControlsTest {
    @Test
    fun createPasswordValidationReportsInlineIssues() {
        assertNull(validateCatalogCreatePassword(""))
        assertEquals(CatalogPasswordIssue.TOO_SHORT, validateCatalogCreatePassword("short"))
        assertEquals(CatalogPasswordIssue.PREDICTABLE, validateCatalogCreatePassword("aaaaaaaaaaaa"))
        assertNull(validateCatalogCreatePassword("Correct-Horse-Battery-99!"))
    }

    @Test
    fun destructiveAndRoutingActionsUseTheHostTransition() = runTest {
        val session = RecordingCatalogSession()
        val password = SensitiveText.from("test password")
        try {
            session.execute(CatalogCommand.Switch, "", "other", password)
            session.execute(CatalogCommand.Lock, "", null, password)
            session.execute(CatalogCommand.Delete, "", "other", password)
            assertEquals(3, session.transitions)
            assertEquals(0, session.accesses)
        } finally {
            password.clear()
        }
    }

    @Test
    fun createAndRenameKeepTheCurrentSlotOpen() = runTest {
        val session = RecordingCatalogSession()
        val password = SensitiveText.from("test password")
        try {
            session.execute(CatalogCommand.Create, "New", null, password)
            session.execute(CatalogCommand.Rename, "New", "legacy", password)
            assertEquals(0, session.transitions)
            assertEquals(2, session.accesses)
        } finally {
            password.clear()
        }
    }

    private class RecordingCatalogSession : CatalogSession {
        var accesses = 0
        var transitions = 0

        override suspend fun access(operation: suspend (VaultCatalogRepository) -> Unit) { accesses++ }

        override suspend fun transition(operation: suspend (VaultCatalogRepository) -> Unit) { transitions++ }
    }
}
