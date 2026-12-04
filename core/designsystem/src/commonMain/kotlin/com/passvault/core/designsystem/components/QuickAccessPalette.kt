package com.passvault.core.designsystem.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.passvault.core.designsystem.platform.projectDialogTestTags
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
fun QuickAccessPalette(entries: List<QuickAccessEntry>, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var index by remember(query) { mutableIntStateOf(0) }
    val matches = entries.filter { it.title.contains(query, ignoreCase = true) }
    val current = if (matches.isEmpty()) -1 else index.coerceIn(matches.indices)
    val focus = remember { FocusRequester() }
    val scroll = rememberLazyListState()
    fun activate(entry: QuickAccessEntry) {
        onDismiss()
        entry.activate()
    }
    Dialog(onDismissRequest = onDismiss) {
        Surface(modifier = Modifier.projectDialogTestTags(), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp).onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && it.key == Key.Escape) {
                    onDismiss()
                    true
                } else false
            }) {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent {
                        if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (it.key) {
                            Key.DirectionDown -> index = (current + 1).coerceAtMost(matches.lastIndex)
                            Key.DirectionUp -> index = (current - 1).coerceAtLeast(0)
                            Key.Enter -> matches.getOrNull(current)?.let(::activate)
                            else -> return@onPreviewKeyEvent false
                        }
                        true
                    },
                    label = { Text(stringResource(Res.string.workspace_quick_access)) },
                )
                if (matches.isEmpty()) Text(stringResource(Res.string.workspace_no_matches), Modifier.padding(12.dp))
                LazyColumn(Modifier.heightIn(max = 420.dp), state = scroll) {
                    itemsIndexed(matches, key = { _, entry -> entry.id }) { position, entry ->
                        Surface(
                            onClick = { activate(entry) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                                role = Role.Button
                                selected = position == current
                            },
                            border = if (position == current) {
                                BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
                            } else null,
                            color = if (position == current) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surface,
                        ) { Text(entry.title, Modifier.padding(12.dp)) }
                    }
                }
            }
        }
        LaunchedEffect(Unit) { focus.requestFocus() }
        LaunchedEffect(current) { if (current >= 0) scroll.scrollToItem(current) }
    }
}
