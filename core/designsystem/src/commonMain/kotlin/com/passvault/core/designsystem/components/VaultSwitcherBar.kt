package com.passvault.core.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
fun VaultSwitcherBar(
    vaults: List<VaultChoice>,
    active: VaultChoice,
    onSelect: (VaultChoice) -> Unit,
    onLockAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f, fill = false)) {
            Surface(
                modifier = Modifier.semantics { role = Role.DropdownList },
                onClick = { expanded = true }, enabled = vaults.size > 1, shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(8.dp).background(active.color, CircleShape))
                    Text(
                        active.name, modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(vaults.size.toString())
                    Icon(
                        if (active.locked) Icons.Default.Lock else Icons.Default.LockOpen,
                        stringResource(
                            if (active.locked) Res.string.workspace_locked else Res.string.workspace_unlocked,
                        ),
                    )
                }
            }
            DropdownMenu(expanded, { expanded = false }) {
                vaults.forEach { vault ->
                    DropdownMenuItem(
                        text = { Text(vault.name) },
                        onClick = {
                            expanded = false
                            onSelect(vault)
                        },
                    )
                }
            }
        }
        IconButton(onClick = onLockAll) {
            Icon(Icons.Default.Lock, stringResource(Res.string.workspace_lock_all))
        }
    }
}
