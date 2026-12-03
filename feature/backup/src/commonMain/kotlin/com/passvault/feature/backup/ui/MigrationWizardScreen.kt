package com.passvault.feature.backup.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

enum class MigrationFormat(val title: String) {
    BitwardenJson("Bitwarden JSON"), BitwardenCsv("Bitwarden CSV"),
    OnePasswordArchive("1Password 1PUX"), OnePasswordCsv("1Password CSV"),
    Kdbx3("KeePass / KeePassXC KDBX 3"), Kdbx4("KeePass / KeePassXC KDBX 4"),
    KeePassXml("KeePass XML"), KeePassCsv("KeePass CSV"),
    GoogleCsv("Google Password Manager CSV"), AppleCsv("Apple Passwords CSV"),
    Csv("CSV"), Json("JSON"), PassVault("PassVault (.pvault)"),
}

enum class ConflictPolicy(val title: StringResource) {
    Skip(Res.string.exp_skip), Overwrite(Res.string.exp_overwrite), KeepBoth(Res.string.exp_both),
}

enum class MigrationItem(val title: StringResource) {
    Login(Res.string.exp_login), Note(Res.string.exp_notes), Identity(Res.string.exp_identity),
    Card(Res.string.exp_card), Other(Res.string.exp_other),
}

data class MigrationPreview(
    val counts: Map<MigrationItem, Int>,
    val folders: Int,
    val duplicates: Int,
    val planId: String,
)

interface MigrationActions {
    fun chooseAndPreview(format: MigrationFormat, policy: ConflictPolicy, result: (MigrationPreview?) -> Unit)
    fun commit(planId: String)
    fun reauthenticateAndExport()
}

data class MigrationState(
    val format: MigrationFormat = MigrationFormat.BitwardenJson,
    val policy: ConflictPolicy = ConflictPolicy.Skip,
    val preview: MigrationPreview? = null,
    val confirming: Boolean = false,
    val acknowledged: Boolean = false,
)

class MigrationWizard(private val actions: MigrationActions?) {
    var state by mutableStateOf(MigrationState())
        private set
    val available get() = actions != null
    private var revision = 0

    fun select(format: MigrationFormat = state.format, policy: ConflictPolicy = state.policy) {
        revision++
        state = state.copy(format = format, policy = policy, preview = null)
    }

    fun preview() {
        val request = ++revision
        state = state.copy(preview = null)
        actions?.chooseAndPreview(state.format, state.policy) { result ->
            if (request == revision) state = state.copy(preview = result)
        }
    }

    fun commit() {
        val plan = state.preview ?: return
        select()
        actions?.commit(plan.planId)
    }

    fun confirm(open: Boolean) { state = state.copy(confirming = open, acknowledged = false) }
    fun acknowledge(value: Boolean) { state = state.copy(acknowledged = state.confirming && value) }

    fun export() {
        if (state.confirming && state.acknowledged) {
            confirm(false)
            actions?.reauthenticateAndExport()
        }
    }
}

@Composable
fun MigrationWizardScreen(wizard: MigrationWizard) {
    val state = wizard.state
    Text(stringResource(Res.string.exp_format))
    Choice(state.format, MigrationFormat.entries, { it.title }) { wizard.select(format = it) }
    Text(stringResource(Res.string.exp_policy))
    Choice(state.policy, ConflictPolicy.entries, { stringResource(it.title) }) { wizard.select(policy = it) }
    Card {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(Res.string.exp_preview), style = MaterialTheme.typography.titleMedium)
            val preview = state.preview
            if (preview == null) Text(stringResource(Res.string.exp_no_preview))
            preview?.counts?.forEach { (type, count) -> Text(stringResource(type.title) + " · " + count) }
            if (preview != null) Text(stringResource(Res.string.exp_counts, preview.folders, preview.duplicates))
        }
    }
    if (!wizard.available) Text(stringResource(Res.string.exp_unavailable))
    Action(Res.string.exp_dry, wizard.available, wizard::preview)
    Action(Res.string.exp_commit, state.preview != null, wizard::commit)
    Action(Res.string.exp_export, wizard.available) { wizard.confirm(true) }
    if (state.confirming) {
        AlertDialog(
            onDismissRequest = { wizard.confirm(false) },
            title = { Text(stringResource(Res.string.exp_export)) },
            text = {
                Column {
                    Text(stringResource(Res.string.exp_risk))
                    Checkbox(state.acknowledged, wizard::acknowledge, Modifier.testTag("migration.ack"))
                    Text(stringResource(Res.string.exp_ack))
                }
            },
            confirmButton = { Action(Res.string.exp_confirm, state.acknowledged && wizard.available, wizard::export) },
            dismissButton = { Action(Res.string.exp_cancel) { wizard.confirm(false) } },
        )
    }
}
