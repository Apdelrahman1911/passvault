@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.shared.navigation.adapters

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.passvault.core.designsystem.components.SecureTextField
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.interchange.ImportCoordinator
import com.passvault.core.interchange.model.ConflictResolutionPolicy
import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeFormat
import com.passvault.core.interchange.model.InterchangeItemType
import com.passvault.feature.backup.ui.ConflictPolicy
import com.passvault.feature.backup.ui.MigrationActions
import com.passvault.feature.backup.ui.MigrationFormat
import com.passvault.feature.backup.ui.MigrationItem
import com.passvault.feature.backup.ui.MigrationPreview
import com.passvault.feature.backup.ui.MigrationWizard
import com.passvault.feature.backup.ui.MigrationWizardScreen
import com.passvault.shared.di.MigrationFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
        return
    }
    key(session) { SharedMigrationControls() }
}

@Composable
private fun SharedMigrationControls() {
    val coordinator = koinInject<ImportCoordinator>()
    val files = koinInject<MigrationFiles>()
    val scope = rememberCoroutineScope()
    var prompt by remember { mutableStateOf<((String) -> Unit)?>(null) }
    var failed by remember { mutableStateOf(false) }
    val actions = remember(coordinator, files, scope) {
        object : MigrationActions {
            private var pending: Triple<String, ImportPlan, ConflictResolutionPolicy>? = null
            private var previewJob: Job? = null

            override fun chooseAndPreview(
                format: MigrationFormat,
                policy: ConflictPolicy,
                result: (MigrationPreview?) -> Unit,
            ) {
                previewJob?.cancel()
                pending = null
                failed = false
                fun preview(password: String?) {
                    previewJob = scope.launch {
                        val secret = password?.encodeToByteArray()
                        try {
                            val plan = files.select(format.interchange(), secret)
                            val preview = withContext(Dispatchers.Default) { coordinator.dryRun(plan) }
                            val id = Uuid.random().toString()
                            pending = Triple(id, plan, when (policy) {
                                ConflictPolicy.Skip -> ConflictResolutionPolicy.SKIP
                                ConflictPolicy.Overwrite -> ConflictResolutionPolicy.OVERWRITE
                                ConflictPolicy.KeepBoth -> ConflictResolutionPolicy.KEEP_BOTH
                            })
                            val counts = preview.counts.entries.groupBy { it.key.category() }
                                .mapValues { (_, rows) -> rows.sumOf { it.value } }
                            result(MigrationPreview(counts, preview.folderCount, preview.duplicates.size, id))
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            failed = true
                            result(null)
                        } finally { secret?.fill(0) }
                    }
                }
                if (format == MigrationFormat.Kdbx3 || format == MigrationFormat.Kdbx4) prompt = ::preview
                else preview(null)
            }

            override fun commit(planId: String) {
                val saved = pending
                pending = null
                if (saved == null || saved.first != planId) {
                    failed = true
                    return
                }
                scope.launch {
                    try { withContext(Dispatchers.Default) { coordinator.commit(saved.second, saved.third) } }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { failed = true }
                }
            }

            override fun reauthenticateAndExport() {
                failed = false
                prompt = { password ->
                    scope.launch {
                        val secret = SensitiveText.from(password)
                        try { files.export(secret) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { failed = true }
                        finally { secret.clear() }
                    }
                }
            }
        }
    }
    MigrationWizardScreen(remember(actions) { MigrationWizard(actions) })
    if (failed) Text(stringResource(Res.string.exp_unavailable))
    prompt?.let { submit ->
        var password by remember(submit) { mutableStateOf("") }
        AlertDialog(onDismissRequest = { prompt = null }, text = {
            SecureTextField(password, { password = it }, label = stringResource(Res.string.ui_password))
        }, confirmButton = {
            TextButton(onClick = { prompt = null; submit(password); password = "" }) {
                Text(stringResource(Res.string.exp_confirm))
            }
        }, dismissButton = {
            TextButton(onClick = { prompt = null }) { Text(stringResource(Res.string.exp_cancel)) }
        })
    }
}

private fun InterchangeItemType.category() = when (this) {
    InterchangeItemType.Login -> MigrationItem.Login
    InterchangeItemType.SecureNote -> MigrationItem.Note
    InterchangeItemType.Identity -> MigrationItem.Identity
    InterchangeItemType.CreditCard, InterchangeItemType.DebitCard -> MigrationItem.Card
    else -> MigrationItem.Other
}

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
