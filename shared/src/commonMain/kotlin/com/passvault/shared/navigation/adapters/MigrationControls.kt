@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.text.UiText
import com.passvault.core.designsystem.text.uiText
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.interchange.CsvFieldMapping
import com.passvault.core.interchange.ImportCoordinator
import com.passvault.core.interchange.VaultImportChanges
import com.passvault.core.interchange.VaultImportInventory
import com.passvault.core.interchange.VaultImportRepository
import com.passvault.core.interchange.VaultImportTargetStore
import com.passvault.core.interchange.model.ConflictResolutionPolicy
import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeFormat
import com.passvault.core.interchange.model.InterchangeItemType
import com.passvault.core.otp.TotpService
import com.passvault.feature.backup.ui.ConflictPolicy
import com.passvault.feature.backup.ui.MigrationActions
import com.passvault.feature.backup.ui.MigrationFormat
import com.passvault.feature.backup.ui.MigrationItem
import com.passvault.feature.backup.ui.MigrationPreview
import com.passvault.feature.backup.ui.MigrationResult
import com.passvault.feature.backup.ui.MigrationWizard
import com.passvault.feature.backup.ui.MigrationWizardScreen
import com.passvault.feature.credential.AttachmentFileSelectionCancelled
import com.passvault.shared.di.MigrationFiles
import com.passvault.shared.di.validateForRoom
import com.passvault.shared.di.validateImportUpdates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

@Composable
internal fun MigrationControls(platform: MigrationActions?) {
    val session = LocalExpansionSession.current
    if (platform != null || session == null) {
        MigrationWizardScreen(remember(platform) { MigrationWizard(platform) })
    } else {
        key(session) { SharedMigrationControls() }
    }
}

@Composable
private fun SharedMigrationControls() {
    val repository = koinInject<VaultImportRepository>()
    val files = koinInject<MigrationFiles>()
    val otp = koinInject<TotpService>()
    val scope = rememberCoroutineScope()
    val actions = remember(repository, files, otp, scope) { SharedMigrationActions(repository, files, otp, scope) }
    val wizard = remember(actions) { MigrationWizard(actions) }
    MigrationWizardScreen(wizard) { format ->
        if (format == MigrationFormat.Json) {
            MigrationVariant(Res.string.migration_passvault_json, actions.passVaultJson, !wizard.state.isWorking) {
                actions.passVaultJson = it
                if (wizard.state.format == MigrationFormat.Json) wizard.select()
            }
        }
        if (format == MigrationFormat.Csv) {
            MigrationVariant(Res.string.migration_encrypted_csv, actions.encryptedCsv, !wizard.state.isWorking) {
                actions.encryptedCsv = it
                if (wizard.state.format == MigrationFormat.Csv) wizard.select()
            }
        }
    }
    actions.prompt?.let { request ->
        MigrationPromptDialog(request, actions, files)
    }
}

@Composable
private fun MigrationVariant(
    title: org.jetbrains.compose.resources.StringResource,
    selected: Boolean,
    enabled: Boolean,
    change: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(selected, enabled, Role.Checkbox, onValueChange = change),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(selected, onCheckedChange = null, enabled = enabled)
        Text(stringResource(title))
    }
}

private class PendingImport(
    val id: String,
    val plan: ImportPlan,
    val policy: ConflictResolutionPolicy,
    val revision: String,
)

private class MigrationPrompt(
    val format: InterchangeFormat,
    val needsPassword: Boolean,
    val export: Boolean = false,
    val cancel: () -> Unit,
    val submit: (String, String, CsvFieldMapping) -> Unit,
) {
    val needsMapping get() = !export && format in setOf(
        InterchangeFormat.GENERIC_CSV, InterchangeFormat.PASSVAULT_ENCRYPTED_CSV,
    )
}

private class SharedMigrationActions(
    private val repository: VaultImportRepository,
    private val files: MigrationFiles,
    private val otp: TotpService,
    private val scope: CoroutineScope,
) : MigrationActions {
    var passVaultJson by mutableStateOf(false)
    var encryptedCsv by mutableStateOf(false)
    var prompt by mutableStateOf<MigrationPrompt?>(null)
    private var pending: PendingImport? = null

    override val exportFormats = listOf(
        MigrationFormat.Json, MigrationFormat.Csv, MigrationFormat.BitwardenJson, MigrationFormat.BitwardenCsv,
        MigrationFormat.OnePasswordCsv, MigrationFormat.OnePasswordArchive, MigrationFormat.KeePassXml,
        MigrationFormat.Kdbx4, MigrationFormat.KeePassCsv, MigrationFormat.GoogleCsv, MigrationFormat.AppleCsv,
    )

    override fun exportFormatDetails(format: MigrationFormat): UiText? = when (resolve(format)) {
        InterchangeFormat.PASSVAULT_JSON -> uiText(Res.string.migration_passvault_json)
        InterchangeFormat.PASSVAULT_ENCRYPTED_CSV -> uiText(Res.string.migration_encrypted_csv)
        else -> null
    }

    override fun chooseAndPreview(
        format: MigrationFormat,
        policy: ConflictPolicy,
        result: (MigrationPreview?) -> Unit,
    ) = requestPreview(format, policy) { result((it as? MigrationResult.Completed)?.value) }

    override fun requestPreview(
        format: MigrationFormat,
        policy: ConflictPolicy,
        result: (MigrationResult<MigrationPreview>) -> Unit,
    ) {
        pending = null
        val target = resolve(format)
        val request = MigrationPrompt(
            target, target.encrypted, cancel = { result(MigrationResult.Cancelled) },
        ) { secret, _, mapping ->
            preview(target, secret, mapping, policy, result)
        }
        if (request.needsPassword || request.needsMapping) prompt = request
        else request.submit("", "", CsvFieldMapping())
    }

    private fun preview(
        format: InterchangeFormat,
        secret: String,
        mapping: CsvFieldMapping,
        policy: ConflictPolicy,
        result: (MigrationResult<MigrationPreview>) -> Unit,
    ) = launchResult(result) {
        val password = secret.takeIf(String::isNotEmpty)?.encodeToByteArray()
        try {
            val selected = files.select(format, password, mapping)
            withContext(Dispatchers.Default) {
                val inventory = repository.read()
                val plan = selected.validateForRoom(otp, inventory)
                val previewRepository = object : VaultImportRepository {
                    override fun read() = inventory
                    override fun publish(expected: VaultImportInventory, changes: VaultImportChanges) =
                        validateImportUpdates(expected, changes)
                }
                val coordinator = ImportCoordinator(VaultImportTargetStore(previewRepository))
                val conflictPolicy = policy.interchange()
                val preview = coordinator.dryRun(plan)
                coordinator.commit(plan, conflictPolicy)
                val id = Uuid.random().toString()
                pending = PendingImport(id, plan, conflictPolicy, inventory.revision)
                val counts = preview.counts.entries.groupBy { it.key.category() }
                    .mapValues { (_, rows) -> rows.sumOf { it.value } }
                MigrationPreview(counts, preview.folderCount, preview.duplicates.size, id)
            }
        } finally {
            password?.fill(0)
        }
    }

    override fun commit(planId: String) = commit(planId) {}

    override fun commit(planId: String, result: (MigrationResult<UiText?>) -> Unit) {
        val saved = pending
        pending = null
        launchResult(result) {
            check(saved != null && saved.id == planId)
            withContext(Dispatchers.Default) {
                val pinned = object : VaultImportRepository by repository {
                    override fun read() = repository.read().also { check(it.revision == saved.revision) }
                }
                val report = ImportCoordinator(VaultImportTargetStore(pinned)).commit(saved.plan, saved.policy)
                uiText(Res.string.migration_import_counts, report.created, report.updated, report.skipped)
            }
        }
    }

    override fun reauthenticateAndExport() = reauthenticateAndExport(MigrationFormat.Json) {}

    override fun reauthenticateAndExport(format: MigrationFormat, result: (MigrationResult<UiText?>) -> Unit) {
        val target = resolve(format)
        prompt = MigrationPrompt(target, needsPassword = true, export = true, cancel = {
            result(MigrationResult.Cancelled)
        }) { password, archive, _ ->
            launchResult(result) {
                val master = SensitiveText.from(password)
                val archivePassword = archive.takeIf(String::isNotEmpty)?.encodeToByteArray()
                try {
                    withContext(Dispatchers.Default) {
                        check(archive.isEmpty() || archive != password)
                        val warnings = files.export(target, master, archivePassword)
                        uiText(Res.string.migration_loss_count, warnings.sumOf { it.count })
                    }
                } finally {
                    master.clear()
                    archivePassword?.fill(0)
                }
            }
        }
    }

    private fun resolve(format: MigrationFormat) = when {
        format == MigrationFormat.Json && passVaultJson -> InterchangeFormat.PASSVAULT_JSON
        format == MigrationFormat.Csv && encryptedCsv -> InterchangeFormat.PASSVAULT_ENCRYPTED_CSV
        else -> format.interchange()
    }

    private fun <T> launchResult(result: (MigrationResult<T>) -> Unit, work: suspend () -> T) {
        scope.launch {
            val value = try {
                MigrationResult.Completed(work())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: AttachmentFileSelectionCancelled) {
                MigrationResult.Cancelled
            } catch (_: Exception) {
                MigrationResult.Failed
            }
            result(value)
        }
    }
}

@Composable
private fun MigrationPromptDialog(request: MigrationPrompt, actions: SharedMigrationActions, files: MigrationFiles) {
    var password by remember(request) { mutableStateOf("") }
    var archive by remember(request) { mutableStateOf("") }
    var columns by remember(request) { mutableStateOf("") }
    var warnings by remember(request) { mutableStateOf<Int?>(null) }
    val mapping = remember(columns) { runCatching { csvMapping(columns) }.getOrNull() }
    val needsArchive = request.export && request.format.encrypted
    val dismiss = { actions.prompt = null; request.cancel() }
    LaunchedEffect(request) {
        if (request.export) {
            try {
                warnings = withContext(Dispatchers.Default) { files.preview(request.format).sumOf { it.count } }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                warnings = null
            }
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                warnings?.let { Text(stringResource(Res.string.migration_loss_count, it)) }
                if (request.needsMapping) OutlinedTextField(
                    columns, { columns = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(Res.string.migration_csv_columns)) },
                    isError = mapping == null,
                )
                MigrationPasswords(request, password, { password = it }, archive, { archive = it })
            }
        },
        confirmButton = {
            TextButton(
                enabled = mapping != null && (!request.needsPassword || password.isNotEmpty()) &&
                    (!needsArchive || archive.isNotEmpty() && archive != password),
                onClick = {
                    actions.prompt = null
                    request.submit(password, archive, requireNotNull(mapping))
                    password = ""
                    archive = ""
                },
            ) { Text(stringResource(Res.string.exp_confirm)) }
        },
        dismissButton = { TextButton(dismiss) { Text(stringResource(Res.string.exp_cancel)) } },
    )
}

@Composable
private fun MigrationPasswords(
    request: MigrationPrompt,
    password: String,
    onPassword: (String) -> Unit,
    archive: String,
    onArchive: (String) -> Unit,
) {
    val archiveLabel = stringResource(Res.string.migration_archive_password)
    if (request.needsPassword) {
        val label = if (request.export) stringResource(Res.string.ui_master_password) else archiveLabel
        SecureTextField(password, onPassword, modifier = Modifier.fillMaxWidth(), label = label)
    }
    if (request.export && request.format.encrypted) {
        SecureTextField(archive, onArchive, modifier = Modifier.fillMaxWidth(), label = archiveLabel)
    }
}

internal fun csvMapping(input: String): CsvFieldMapping {
    if (input.isBlank()) return CsvFieldMapping()
    val values = input.split(',').associate { pair ->
        val key = pair.substringBefore('=').trim()
        val index = pair.substringAfter('=', "").trim().toInt()
        require(key in CSV_COLUMNS && index in 1..256)
        key to index - 1
    }
    require(values.size == input.split(',').size)
    return CsvFieldMapping(values)
}

private val CSV_COLUMNS = setOf(
    "title", "type", "username", "password", "url", "notes", "totp", "folder", "favorite", "tags",
)

private val InterchangeFormat.encrypted get() = this in setOf(
    InterchangeFormat.KEEPASS_KDBX, InterchangeFormat.PASSVAULT_ENCRYPTED_CSV,
)

private fun ConflictPolicy.interchange() = when (this) {
    ConflictPolicy.Skip -> ConflictResolutionPolicy.SKIP
    ConflictPolicy.Overwrite -> ConflictResolutionPolicy.OVERWRITE
    ConflictPolicy.KeepBoth -> ConflictResolutionPolicy.KEEP_BOTH
}

private fun InterchangeItemType.category() = when (this) {
    InterchangeItemType.Login -> MigrationItem.Login
    InterchangeItemType.SecureNote -> MigrationItem.Note
    InterchangeItemType.Identity -> MigrationItem.Identity
    InterchangeItemType.CreditCard, InterchangeItemType.DebitCard -> MigrationItem.Card
    else -> MigrationItem.Other
}

@Suppress("CyclomaticComplexMethod")
private fun MigrationFormat.interchange() = when (this) {
    MigrationFormat.BitwardenJson -> InterchangeFormat.BITWARDEN_JSON
    MigrationFormat.BitwardenCsv -> InterchangeFormat.BITWARDEN_CSV
    MigrationFormat.OnePasswordArchive -> InterchangeFormat.ONEPASSWORD_1PUX
    MigrationFormat.OnePasswordCsv -> InterchangeFormat.ONEPASSWORD_CSV
    MigrationFormat.Kdbx3, MigrationFormat.Kdbx4 -> InterchangeFormat.KEEPASS_KDBX
    MigrationFormat.KeePassXml -> InterchangeFormat.KEEPASS_XML
    MigrationFormat.KeePassCsv -> InterchangeFormat.KEEPASS_CSV
    MigrationFormat.GoogleCsv -> InterchangeFormat.GOOGLE_CSV
    MigrationFormat.AppleCsv -> InterchangeFormat.APPLE_CSV
    MigrationFormat.Csv -> InterchangeFormat.GENERIC_CSV
    MigrationFormat.Json -> InterchangeFormat.GENERIC_JSON
    MigrationFormat.PassVault -> InterchangeFormat.PASSVAULT_ENCRYPTED_BACKUP
}
