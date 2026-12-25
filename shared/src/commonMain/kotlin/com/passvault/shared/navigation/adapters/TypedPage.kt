package com.passvault.shared.navigation.adapters

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import com.passvault.core.designsystem.components.PassVaultAdaptiveDropDown
import io.github.nativra.ui.ExperimentalNativraUiApi
import io.github.nativra.ui.button.AdaptiveIconButton
import io.github.nativra.ui.dropdown.AdaptiveDropDownItem
import io.github.nativra.ui.uikit.UIKitImage
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.DockAwareSnackbarHost
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.components.dockAwareBottomPadding
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.platform.passVaultTopAppBarColors
import com.passvault.core.domain.item.VaultItemType
import org.jetbrains.compose.resources.stringResource

internal val VaultItemType.tile: ImageVector
    get() = when (this) {
        VaultItemType.LOGIN -> Icons.Default.Lock
        VaultItemType.CREDIT_CARD, VaultItemType.DEBIT_CARD -> Icons.Default.CreditCard
        VaultItemType.SECURE_NOTE -> Icons.Default.Description
        VaultItemType.IDENTITY, VaultItemType.PASSPORT, VaultItemType.DRIVERS_LICENSE -> Icons.Default.Badge
        VaultItemType.SSH_KEY, VaultItemType.API_KEY, VaultItemType.LICENSE_KEY -> Icons.Default.VpnKey
        VaultItemType.WIFI_CREDENTIAL -> Icons.Default.Wifi
        VaultItemType.DATABASE_CREDENTIAL -> Icons.Default.Storage
        VaultItemType.SERVER_CREDENTIAL -> Icons.Default.Dns
        VaultItemType.RECOVERY_CODES -> Icons.Default.Password
        VaultItemType.BANK_ACCOUNT -> Icons.Default.AccountBalance
        VaultItemType.ENCRYPTED_FILE -> Icons.Default.AttachFile
        VaultItemType.CERTIFICATE -> Icons.Default.VerifiedUser
        VaultItemType.CUSTOM_TEMPLATE -> Icons.Default.Dashboard
    }

internal val VaultItemType.section
    get() = when (this) {
        VaultItemType.WIFI_CREDENTIAL -> Res.string.typed_network
        VaultItemType.CREDIT_CARD, VaultItemType.DEBIT_CARD -> Res.string.typed_card
        VaultItemType.BANK_ACCOUNT -> Res.string.typed_bank
        VaultItemType.SSH_KEY -> Res.string.typed_keys
        VaultItemType.DATABASE_CREDENTIAL -> Res.string.typed_connection
        VaultItemType.SERVER_CREDENTIAL -> Res.string.item_host
        VaultItemType.IDENTITY -> Res.string.typed_personal
        VaultItemType.LICENSE_KEY -> Res.string.typed_software
        VaultItemType.RECOVERY_CODES -> Res.string.typed_backup
        else -> label
    }

internal val VaultItemType.iosSymbol: String
    get() = when (this) {
        VaultItemType.LOGIN -> "lock"
        VaultItemType.CREDIT_CARD, VaultItemType.DEBIT_CARD -> "creditcard"
        VaultItemType.SECURE_NOTE -> "doc.text"
        VaultItemType.IDENTITY, VaultItemType.PASSPORT, VaultItemType.DRIVERS_LICENSE -> "person.text.rectangle"
        VaultItemType.SSH_KEY, VaultItemType.API_KEY, VaultItemType.LICENSE_KEY -> "key"
        VaultItemType.WIFI_CREDENTIAL -> "wifi"
        VaultItemType.DATABASE_CREDENTIAL -> "cylinder"
        VaultItemType.SERVER_CREDENTIAL -> "server.rack"
        VaultItemType.RECOVERY_CODES -> "key.horizontal"
        VaultItemType.BANK_ACCOUNT -> "building.columns"
        VaultItemType.ENCRYPTED_FILE -> "paperclip"
        VaultItemType.CERTIFICATE -> "checkmark.seal"
        VaultItemType.CUSTOM_TEMPLATE -> "square.grid.2x2"
    }

@OptIn(ExperimentalNativraUiApi::class)
@Composable
internal fun ItemTypeSelector(type: VaultItemType, enabled: Boolean, select: (VaultItemType) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val iosItems = VaultItemType.entries.map { option ->
        AdaptiveDropDownItem(
            title = stringResource(option.label),
            iosIcon = UIKitImage.SystemName(if (type == option) "checkmark" else option.iosSymbol),
            onClick = {
                menu = false
                select(option)
            },
        )
    }
    Box {
        OutlinedButton(
            onClick = { menu = true }, enabled = enabled,
            modifier = Modifier.fillMaxWidth().testTag("secret.type"),
            shape = MaterialTheme.shapes.large,
        ) {
            Icon(type.tile, null)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(type.label), Modifier.weight(1f))
            Icon(Icons.Default.ArrowDropDown, stringResource(Res.string.typed_type))
        }
        PassVaultAdaptiveDropDown(
            expanded = menu,
            onDismissRequest = { menu = false },
            iosItems = iosItems,
            modifier = Modifier.heightIn(max = 440.dp),
        ) {
            VaultItemType.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(stringResource(option.label)) },
                    leadingIcon = { Icon(option.tile, null) },
                    trailingIcon = { if (type == option) Icon(Icons.Default.Check, null) },
                    onClick = { menu = false; select(option) },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TypedPage(
    tag: String,
    back: () -> Unit,
    feedback: SnackbarHostState,
    actions: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        modifier = Modifier.testTag(tag).imePadding(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { DockAwareSnackbarHost(feedback) },
        topBar = {
            TopAppBar(
                title = {},
                colors = passVaultTopAppBarColors(),
                navigationIcon = {
                    AdaptiveIconButton(back, Modifier.padding(start = 8.dp).testTag("nav.back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back))
                    }
                },
                actions = actions,
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 760.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = dockAwareBottomPadding()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                content = content,
            )
        }
    }
}

@Composable
internal fun TypedSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    EditorialPanel(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        content()
    }
}
