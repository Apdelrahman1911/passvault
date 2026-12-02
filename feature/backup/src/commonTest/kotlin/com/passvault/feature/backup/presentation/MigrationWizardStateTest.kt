package com.passvault.feature.backup.presentation

import com.passvault.feature.backup.ui.ConflictPolicy
import com.passvault.feature.backup.ui.MigrationActions
import com.passvault.feature.backup.ui.MigrationFormat
import com.passvault.feature.backup.ui.MigrationPreview
import com.passvault.feature.backup.ui.MigrationWizard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MigrationWizardStateTest {
    @Test
    fun changingPolicyInvalidatesPendingPreviewAndCommitConsumesPlanOnce() {
        val actions = RecordingActions()
        val wizard = MigrationWizard(actions)
        val preview = MigrationPreview(emptyMap(), 0, 0, "plan")
        wizard.preview()
        wizard.select(policy = ConflictPolicy.KeepBoth)
        actions.receive(preview)
        assertNull(wizard.state.preview)
        wizard.commit()
        assertEquals(0, actions.commits.size)
        wizard.preview()
        actions.receive(preview)
        wizard.commit()
        wizard.commit()
        assertEquals(listOf("plan"), actions.commits.toList())
    }

    private class RecordingActions : MigrationActions {
        lateinit var receive: (MigrationPreview?) -> Unit
        val commits = mutableListOf<String>()

        override fun chooseAndPreview(
            format: MigrationFormat,
            policy: ConflictPolicy,
            result: (MigrationPreview?) -> Unit,
        ) { receive = result }
        override fun commit(planId: String) { commits += planId }
        override fun reauthenticateAndExport() = error("Unexpected export")
    }
}
