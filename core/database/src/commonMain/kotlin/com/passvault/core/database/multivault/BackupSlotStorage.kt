package com.passvault.core.database.multivault

import com.passvault.core.database.backup.BackupContentSource
import com.passvault.core.domain.model.SensitiveText

/** Restores only into a newly provisioned slot and authenticates its restored vault before returning. */
interface BackupSlotStorage {
    suspend fun restore(
        slot: VaultStorageSlot,
        source: BackupContentSource,
        backupPassword: SensitiveText,
        vaultPassword: SensitiveText,
    )
}
