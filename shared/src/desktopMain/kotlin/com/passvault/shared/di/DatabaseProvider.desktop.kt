package com.passvault.shared.di

import com.passvault.core.database.VaultDatabaseBootstrap
import com.passvault.core.database.multivault.VaultStorageSlot
import okio.Path
import okio.Path.Companion.toPath
import com.passvault.desktop.security.createOrHardenPrivateDesktopDirectory

@Suppress("UNUSED_PARAMETER")
actual fun createDatabaseBootstrap(context: Any): VaultDatabaseBootstrap =
    com.passvault.core.database.createDatabaseBootstrap()

internal actual fun createSlotBootstrap(context: Any, slot: VaultStorageSlot): VaultDatabaseBootstrap =
    com.passvault.core.database.createDatabaseBootstrap(slot)

internal actual fun vaultCatalogDirectory(context: Any): Path {
    val home = java.nio.file.Path.of(System.getProperty("user.home"))
    val app = createOrHardenPrivateDesktopDirectory(home.resolve(".passvault"))
    return createOrHardenPrivateDesktopDirectory(app.resolve("catalog")).toString().toPath()
}
