package com.passvault.shared.navigation.adapters

import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.designsystem.generated.resources.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.passvault.core.domain.model.Folder
import com.passvault.core.domain.model.Tag
import com.passvault.core.domain.repository.FolderRepository
import com.passvault.core.domain.repository.TagRepository
import com.passvault.core.security.productivity.BulkOperation
import com.passvault.core.security.productivity.BulkOperationsCoordinator
import com.passvault.shared.di.BulkSelection
import com.passvault.shared.di.ExpansionSession
import com.passvault.shared.di.summaries
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf

@Composable
internal fun BulkControls(showTrash: Boolean, changed: suspend () -> Unit) {
    val current = LocalExpansionSession.current ?: return
    key(current, showTrash) {
        val items = koinInject<VaultItemRepository>()
        val folders = koinInject<FolderRepository>()
        val tags = koinInject<TagRepository>()
        val session = koinInject<ExpansionSession>()
        var selection by remember { mutableStateOf<BulkSelection?>(null) }
        var titles by remember { mutableStateOf(emptyMap<String, String>()) }
        var destinations by remember { mutableStateOf(emptyList<Folder>()) }
        var labels by remember { mutableStateOf(emptyList<Tag>()) }
        var trash by remember { mutableStateOf(false) }
        suspend fun load(deleted: Boolean) {
            session.requireCurrent()
            val rows = items.summaries(trash = deleted)
            destinations = if (deleted) emptyList() else folders.getAll().getOrThrow()
            labels = if (deleted) emptyList() else tags.getAll().getOrThrow()
            session.requireCurrent()
            selection = BulkSelection(session, rows.associate { it.id.value to it.revision })
            titles = rows.associate { it.id.value to it.title }
            trash = deleted
        }
        ItemAction(Res.string.ui_all_items, icon = Icons.AutoMirrored.Filled.List) { load(false) }
        if (showTrash) {
            ItemAction(Res.string.trash_bulk_select, icon = Icons.Default.CheckCircle) { load(true) }
        }
        selection?.let { snapshot -> key(snapshot) {
            val coordinator = koinInject<BulkOperationsCoordinator> { parametersOf(snapshot) }
            var ids by remember { mutableStateOf(emptySet<String>()) }
            LazyColumn(Modifier.heightIn(max = 280.dp)) {
                items(titles.entries.toList(), key = { it.key }) { (id, title) ->
                    FilterChip(id in ids, { ids = if (id in ids) ids - id else ids + id }, { Text(title) })
                }
            }
            suspend fun apply(operation: BulkOperation) {
                coordinator.apply(snapshot.tickets.filterKeys { it in ids }, operation) { _, _ -> }
                selection = null
                titles = emptyMap()
                changed()
            }
            if (ids.isNotEmpty()) {
                if (trash) ItemAction(Res.string.trash_bulk_restore) { apply(BulkOperation.Restore) }
                else {
                    BulkEditActions(destinations, labels, ::apply)
                }
            }
        } }
    }
}

@Composable
private fun BulkEditActions(destinations: List<Folder>, labels: List<Tag>, apply: suspend (BulkOperation) -> Unit) {
    ConfirmItemAction(Res.string.item_to_trash, Res.string.item_trash_notice) {
        apply(BulkOperation.Trash)
    }
    Text(stringResource(Res.string.ui_folder))
    ItemAction(Res.string.ui_no_folder) { apply(BulkOperation.Move(null)) }
    destinations.forEach {
        Text(it.name)
        ItemAction(Res.string.exp_confirm) { apply(BulkOperation.Move(it.id.value)) }
    }
    if (labels.isNotEmpty()) Text(stringResource(Res.string.credential_tag_selector))
    labels.forEach {
        Text(it.name)
        ItemAction(Res.string.action_add) { apply(BulkOperation.AddTag(it.id.value)) }
        ItemAction(Res.string.ui_remove) { apply(BulkOperation.RemoveTag(it.id.value)) }
    }
}
