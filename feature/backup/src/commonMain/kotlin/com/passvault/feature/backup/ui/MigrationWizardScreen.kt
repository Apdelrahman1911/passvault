package com.passvault.feature.backup.ui

import androidx.compose.material3.Surface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.EditorialChoice
import com.passvault.core.designsystem.components.EditorialIconTile
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.EditorialSectionLabel
import com.passvault.core.designsystem.components.PassVaultAdaptiveSheetDialog
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.text.UiText
import com.passvault.core.designsystem.text.resolve
import com.passvault.core.designsystem.text.uiText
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

sealed interface MigrationResult<out T> {
    data class Completed<T>(val value: T) : MigrationResult<T>
    data object Cancelled : MigrationResult<Nothing>
    data object Failed : MigrationResult<Nothing>
    data object Submitted : MigrationResult<Nothing>
}

interface MigrationActions {
    fun chooseAndPreview(format: MigrationFormat, policy: ConflictPolicy, result: (MigrationPreview?) -> Unit)
    fun commit(planId: String)
    fun reauthenticateAndExport()

    val exportFormats: List<MigrationFormat> get() = listOf(MigrationFormat.Json)
    fun exportFormatDetails(format: MigrationFormat): UiText? = null

    fun requestPreview(
        format: MigrationFormat,
        policy: ConflictPolicy,
        result: (MigrationResult<MigrationPreview>) -> Unit,
    ) = chooseAndPreview(format, policy) {
        result(if (it == null) MigrationResult.Cancelled else MigrationResult.Completed(it))
    }

    fun commit(planId: String, result: (MigrationResult<UiText?>) -> Unit) {
        commit(planId)
        result(MigrationResult.Submitted)
    }

    fun reauthenticateAndExport(format: MigrationFormat, result: (MigrationResult<UiText?>) -> Unit) {
        if (format != MigrationFormat.Json) {
            result(MigrationResult.Failed)
            return
        }
        reauthenticateAndExport()
        result(MigrationResult.Submitted)
    }
}

data class MigrationState(
    val format: MigrationFormat = MigrationFormat.BitwardenJson,
    val policy: ConflictPolicy = ConflictPolicy.Skip,
    val preview: MigrationPreview? = null,
    val confirming: Boolean = false,
    val acknowledged: Boolean = false,
    val exportFormat: MigrationFormat = MigrationFormat.Json,
    val isWorking: Boolean = false,
    val statusMessage: UiText? = null,
    val completionSummary: UiText? = null,
)

class MigrationWizard(private val actions: MigrationActions?) {
    val exportFormats = actions?.exportFormats.orEmpty().distinct()
    var state by mutableStateOf(MigrationState(exportFormat = exportFormats.firstOrNull() ?: MigrationFormat.Json))
        private set
    val available get() = actions != null
    private var revision = 0

    val exportFormatDetails: UiText? get() = actions?.exportFormatDetails(state.exportFormat)

    fun select(format: MigrationFormat = state.format, policy: ConflictPolicy = state.policy) {
        revision++
        state = state.copy(
            format = format, policy = policy, preview = null, isWorking = false,
            statusMessage = null, completionSummary = null,
        )
    }

    fun selectExportFormat(format: MigrationFormat) {
        if (!state.isWorking && format in exportFormats) state = state.copy(exportFormat = format)
    }

    fun preview() {
        val handler = actions ?: return
        if (state.isWorking) return
        val request = begin(Res.string.migration_preview_pending)
        handler.requestPreview(state.format, state.policy) { result ->
            if (request == revision) {
                val preview = if (result is MigrationResult.Completed) result.value else null
                finish(result, Res.string.migration_preview_complete)
                state = state.copy(preview = preview)
            }
        }
    }

    fun commit() {
        val handler = actions ?: return
        val plan = state.preview?.takeUnless { state.isWorking } ?: return
        val request = begin(Res.string.migration_import_pending)
        handler.commit(plan.planId) { result ->
            if (request == revision) {
                finish(result, Res.string.migration_import_complete, summary(result))
                if (result != MigrationResult.Cancelled) state = state.copy(preview = null)
            }
        }
    }

    fun confirm(open: Boolean) {
        if (!open || !state.isWorking) state = state.copy(confirming = open, acknowledged = false)
    }

    fun acknowledge(value: Boolean) { state = state.copy(acknowledged = state.confirming && value) }

    fun export() {
        val handler = actions ?: return
        if (!state.confirming || !state.acknowledged || state.isWorking) return
        confirm(false)
        val request = begin(Res.string.migration_export_pending)
        handler.reauthenticateAndExport(state.exportFormat) { result ->
            if (request == revision) finish(result, Res.string.migration_export_complete, summary(result))
        }
    }

    private fun begin(label: StringResource): Int {
        state = state.copy(isWorking = true, statusMessage = uiText(label), completionSummary = null)
        return ++revision
    }

    private fun finish(
        result: MigrationResult<*>,
        success: StringResource,
        summary: UiText? = null,
    ) {
        revision++
        val message = when (result) {
            is MigrationResult.Completed -> success
            MigrationResult.Cancelled -> Res.string.migration_cancelled
            MigrationResult.Failed -> Res.string.migration_failed
            MigrationResult.Submitted -> Res.string.migration_submitted
        }
        state = state.copy(isWorking = false, statusMessage = uiText(message), completionSummary = summary)
    }

    private fun summary(result: MigrationResult<UiText?>): UiText? =
        if (result is MigrationResult.Completed) result.value else null
}

@Composable
fun MigrationWizardScreen(
    wizard: MigrationWizard,
    variant: @Composable (MigrationFormat) -> Unit = {},
) {
    EditorialSectionLabel(stringResource(Res.string.migration_import_title))
    EditorialPanel(Modifier.fillMaxWidth()) { ImportOptions(wizard, variant) }
    EditorialSectionLabel(stringResource(Res.string.migration_export_title))
    EditorialPanel(Modifier.fillMaxWidth()) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f),
            shape = MaterialTheme.shapes.medium,
        ) {
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Default.Warning, null, tint = MaterialTheme.colorScheme.error)
                Text(
                    stringResource(Res.string.exp_risk),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        ExportOptions(wizard, variant)
    }
    if (wizard.state.confirming) ExportRiskDialog(wizard, wizard.state)
}

@Composable
private fun ImportOptions(wizard: MigrationWizard, variant: @Composable (MigrationFormat) -> Unit) {
    val state = wizard.state
    Text(stringResource(Res.string.exp_format))
    EditorialChoice(
        state.format,
        MigrationFormat.entries.filterNot { it == MigrationFormat.PassVault },
        { it.title },
        enabled = !state.isWorking,
    ) {
        wizard.select(format = it)
    }
    variant(state.format)
    Text(stringResource(Res.string.exp_policy))
    EditorialChoice(state.policy, ConflictPolicy.entries, { stringResource(it.title) }, enabled = !state.isWorking) {
        wizard.select(policy = it)
    }
    EditorialPanel(
        Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        contentPadding = PaddingValues(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            EditorialIconTile(Icons.Default.Info)
            Column(Modifier.weight(1f)) {
                Text(stringResource(Res.string.exp_preview), style = MaterialTheme.typography.titleMedium)
                val preview = state.preview
                if (preview == null) Text(stringResource(Res.string.exp_no_preview))
                preview?.counts?.forEach { (type, count) -> Text(stringResource(type.title) + " · " + count) }
                if (preview != null) Text(stringResource(Res.string.exp_counts, preview.folders, preview.duplicates))
            }
        }
    }
    MigrationStatus(state)
    if (!wizard.available) Text(stringResource(Res.string.exp_unavailable))
    Button(wizard::preview, Modifier.fillMaxWidth(), enabled = wizard.available && !state.isWorking) {
        Text(stringResource(Res.string.exp_dry))
    }
    val commitEnabled = state.preview != null && !state.isWorking
    OutlinedButton(
        onClick = wizard::commit,
        modifier = Modifier.fillMaxWidth(),
        enabled = commitEnabled,
        border = BorderStroke(
            1.dp,
            if (commitEnabled) {
                MaterialTheme.colorScheme.outline
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
    ) {
        Text(stringResource(Res.string.exp_commit))
    }
}

@Composable
private fun ExportOptions(wizard: MigrationWizard, variant: @Composable (MigrationFormat) -> Unit) {
    val state = wizard.state
    if (wizard.exportFormats.isNotEmpty()) {
        Text(stringResource(Res.string.migration_export_format))
        EditorialChoice(state.exportFormat, wizard.exportFormats, { it.title }, enabled = !state.isWorking) {
            wizard.selectExportFormat(it)
        }
    }
    variant(state.exportFormat)
    val exportEnabled = wizard.exportFormats.isNotEmpty() && !state.isWorking
    OutlinedButton(
        onClick = { wizard.confirm(true) },
        modifier = Modifier.fillMaxWidth(),
        enabled = exportEnabled,
        border = BorderStroke(
            1.dp,
            if (exportEnabled) {
                MaterialTheme.colorScheme.outline
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
    ) { Text(stringResource(Res.string.exp_export)) }
}

@Composable
private fun MigrationStatus(state: MigrationState) {
    if (state.isWorking) LinearProgressIndicator(Modifier.testTag("migration.progress").fillMaxWidth())
    state.statusMessage?.let {
        Text(it.resolve(), Modifier.testTag("migration.status").semantics { liveRegion = LiveRegionMode.Polite })
    }
    state.completionSummary?.let { Text(it.resolve(), Modifier.testTag("migration.completion")) }
}

@Composable
private fun ExportRiskDialog(wizard: MigrationWizard, state: MigrationState) {
    PassVaultAdaptiveSheetDialog(
        onDismissRequest = { wizard.confirm(false) },
        title = stringResource(Res.string.exp_export),
        confirmAction = {
            TextButton(
                onClick = wizard::export,
                enabled = state.acknowledged && wizard.available,
            ) { Text(stringResource(Res.string.exp_confirm)) }
        },
        dismissAction = {
            TextButton(onClick = { wizard.confirm(false) }) {
                Text(stringResource(Res.string.exp_cancel))
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(state.exportFormat.title)
            Text(stringResource(Res.string.exp_risk))
            wizard.exportFormatDetails?.let { Text(it.resolve()) }
            Row(
                Modifier.testTag("migration.ack").fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(
                        value = state.acknowledged,
                        role = Role.Checkbox,
                        onValueChange = wizard::acknowledge,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(state.acknowledged, onCheckedChange = null, modifier = Modifier.padding(8.dp))
                Text(stringResource(Res.string.exp_ack))
            }
        }
    }
}
