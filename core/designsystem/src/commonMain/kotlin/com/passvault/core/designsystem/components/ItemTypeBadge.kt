package com.passvault.core.designsystem.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource

@Composable
fun ItemTypeBadge(type: VaultItemType, modifier: Modifier = Modifier, decorative: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val tint = when (type) {
        VaultItemType.Login, VaultItemType.Ssh, VaultItemType.Api, VaultItemType.Recovery -> colors.primaryContainer
        VaultItemType.Bank, VaultItemType.Card, VaultItemType.Wallet, VaultItemType.License -> colors.tertiaryContainer
        else -> colors.secondaryContainer
    }
    Surface(modifier.size(40.dp), shape = MaterialTheme.shapes.small, color = tint) {
        Box(contentAlignment = Alignment.Center) {
            Icon(type.icon, if (decorative) null else stringResource(type.label))
        }
    }
}
