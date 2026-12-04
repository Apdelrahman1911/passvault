package com.passvault.shared.di

import com.passvault.core.database.VaultDatabaseBootstrap
import com.passvault.core.database.multivault.VaultStorageSlot
import okio.Path

/** Creates the platform database bootstrap and recovery boundary. */
expect fun createDatabaseBootstrap(context: Any): VaultDatabaseBootstrap

internal expect fun createSlotBootstrap(context: Any, slot: VaultStorageSlot): VaultDatabaseBootstrap

/** An installation-private directory, separate from any wipeable vault slot. */
internal expect fun vaultCatalogDirectory(context: Any): Path
