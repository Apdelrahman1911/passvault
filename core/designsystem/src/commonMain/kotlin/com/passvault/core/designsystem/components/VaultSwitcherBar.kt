package com.passvault.core.designsystem.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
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
import com.passvault.core.designsystem.tokens.Spacing
import io.github.apdelrahman1911.nativecmpkit.ui.ExperimentalNativeCmpKitUiApi
import io.github.apdelrahman1911.nativecmpkit.ui.button.AdaptiveIconButton
import io.github.apdelrahman1911.nativecmpkit.ui.dropdown.AdaptiveDropDown
import io.github.apdelrahman1911.nativecmpkit.ui.dropdown.AdaptiveDropDownItem
import io.github.apdelrahman1911.nativecmpkit.ui.uikit.UIKitImage
import org.jetbrains.compose.resources.stringResource

/**
 * Active-vault selector pill plus the "lock all vaults" action.
 *
 * The pill shows a color dot, the vault name, a vault-count badge, the lock-state icon (whose content
 * description doubles as the stable automation target) and, when more than one vault exists, a dropdown
 * affordance. The lock-all action is a separate outlined icon button so it never reads as a second status icon.
 */
@OptIn(ExperimentalNativeCmpKitUiApi::class)
@Composable
fun VaultSwitcherBar(
    vaults: List<VaultChoice>,
    active: VaultChoice,
    onSelect: (VaultChoice) -> Unit,
    onLockAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val canSwitch = vaults.size > 1
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f, fill = false)) {
            Surface(
                modifier = Modifier.semantics { role = Role.DropdownList },
                onClick = { expanded = true }, enabled = canSwitch, shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                VaultSwitcherPillContent(active, vaults.size, canSwitch)
            }
            VaultSwitcherDropdown(
                expanded = expanded,
                vaults = vaults,
                active = active,
                onDismiss = { expanded = false },
                onSelect = { vault ->
                    expanded = false
                    onSelect(vault)
                },
            )
        }
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            AdaptiveIconButton(onClick = onLockAll) {
                Icon(Icons.Default.Lock, stringResource(Res.string.workspace_lock_all), Modifier.size(20.dp))
            }
        }
    }
}

@OptIn(ExperimentalNativeCmpKitUiApi::class)
@Composable
private fun androidx.compose.foundation.layout.BoxScope.VaultSwitcherDropdown(
    expanded: Boolean,
    vaults: List<VaultChoice>,
    active: VaultChoice,
    onDismiss: () -> Unit,
    onSelect: (VaultChoice) -> Unit,
) {
    AdaptiveDropDown(
        expanded = expanded,
        onDismissRequest = onDismiss,
        iosItems = vaults.map { vault ->
            AdaptiveDropDownItem(
                title = vault.name,
                iosIcon = UIKitImage.SystemName(
                    if (vault.id == active.id) "checkmark" else if (vault.locked) "lock" else "lock.open",
                ),
                onClick = { onSelect(vault) },
            )
        },
    ) {
        vaults.forEach { vault ->
            DropdownMenuItem(
                text = { Text(vault.name) },
                leadingIcon = { Box(Modifier.size(8.dp).background(vault.color, CircleShape)) },
                trailingIcon = if (vault.id == active.id) {
                    { Icon(Icons.Default.Check, contentDescription = null) }
                } else {
                    null
                },
                onClick = { onSelect(vault) },
            )
        }
    }
}

@Composable
private fun VaultSwitcherPillContent(active: VaultChoice, vaultCount: Int, canSwitch: Boolean) {
    Row(
        Modifier
            .heightIn(min = 44.dp)
            .padding(start = 10.dp, end = if (canSwitch) 6.dp else 10.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(active.color, CircleShape))
        Text(
            active.name, modifier = Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text(
            vaultCount.toString(),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier
                .background(
                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.12f),
                    CircleShape,
                )
                .padding(horizontal = 7.dp, vertical = 1.dp),
        )
        Icon(
            if (active.locked) Icons.Default.Lock else Icons.Default.LockOpen,
            stringResource(
                if (active.locked) Res.string.workspace_locked else Res.string.workspace_unlocked,
            ),
            modifier = Modifier.size(18.dp),
        )
        if (canSwitch) {
            Icon(Icons.Default.ArrowDropDown, contentDescription = null, modifier = Modifier.size(20.dp))
        }
    }
}
