package com.passvault.shared.di

import com.passvault.core.database.backup.VaultBackupService
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.repository.FolderRepository
import com.passvault.core.security.ClipboardService
import com.passvault.core.sync.sharing.FileShareConsumptionStore
import com.passvault.core.sync.sharing.ItemSharing
import com.passvault.core.sync.transport.SyncHttpClient
import com.passvault.shared.expansion.ExpansionAudit
import com.passvault.shared.expansion.ExpansionContext
import com.passvault.shared.expansion.ExpansionIdentity
import com.passvault.shared.expansion.DeveloperProfiles
import com.passvault.shared.expansion.EncryptedSharing
import com.passvault.shared.expansion.LiveExpansionPanels
import com.passvault.shared.expansion.LiveSyncDevicesController
import com.passvault.shared.expansion.ScheduledBackupController
import com.passvault.shared.expansion.SharingTrust
import com.passvault.shared.expansion.SodiumAgreementKey
import com.passvault.shared.expansion.createExpansionRecovery
import com.passvault.shared.expansion.createVaultSync
import com.passvault.shared.expansion.platformCertificateExpiry
import kotlinx.coroutines.coroutineScope

internal class LiveExpansionServices(
    val context: ExpansionContext,
    private val items: VaultItemRepository,
    private val folders: FolderRepository,
    private val clipboard: ClipboardService,
    private val backup: VaultBackupService,
    private val keys: VaultSessionManager,
) {
    suspend fun run(block: suspend (LiveExpansionPanels, LiveSyncDevicesController) -> Unit) {
        val audit = ExpansionAudit(context.state("audit"))
        val identity = ExpansionIdentity.load(context)
        try {
            val trust = SharingTrust(context.state("sharing-trust"), identity.local)
            trust.refresh()
            val sharing = EncryptedSharing(
                items, ItemSharing(context.crypto, identity.signing(trust::signing), ::SodiumAgreementKey),
                identity.agreement, FileShareConsumptionStore(context.directory / "share-receipts"),
                trust::recipient, { trust.allows(it.sender) }, context.crypto, trust = trust,
            )
            val recovery = createExpansionRecovery(context)
            try {
                val panels = LiveExpansionPanels(
                    requireCurrent = context::requireCurrent,
                    copySensitive = { text ->
                        context.requireCurrent()
                        clipboard.copySensitive(text)
                    },
                    recovery = recovery.recovery, emergency = recovery.emergency, audit = audit,
                    backups = ScheduledBackupController(
                        context.state("backup-schedule"), backup, keys, context.directory / "backups",
                    ),
                    sharing = sharing, profiles = DeveloperProfiles(items, folders, platformCertificateExpiry()),
                    authentication = context.authentication,
                )
                coroutineScope {
                    val sync = createVaultSync(context, items, identity, this, audit, expansionHttpClient())
                    block(panels, sync)
                }
            } finally {
                recovery.close?.invoke()
            }
        } finally {
            identity.close()
        }
    }
}

internal expect fun expansionHttpClient(): SyncHttpClient
