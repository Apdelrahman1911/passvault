package com.passvault.shared.di

import android.content.Context
import java.io.File
import com.passvault.core.database.VaultDatabaseBootstrap
import com.passvault.core.database.multivault.VaultStorageSlot
import okio.Path
import okio.Path.Companion.toPath

actual fun createDatabaseBootstrap(context: Any): VaultDatabaseBootstrap =
    com.passvault.core.database.createDatabaseBootstrap(context as Context)

internal actual fun createSlotBootstrap(context: Any, slot: VaultStorageSlot): VaultDatabaseBootstrap =
    com.passvault.core.database.createDatabaseBootstrap(context as Context, slot)

internal actual fun vaultCatalogDirectory(context: Any): Path {
    val parent = (context as Context).noBackupFilesDir.canonicalFile
    val directory = File(parent, "catalog")
    check(directory.canonicalFile == directory && (directory.mkdir() || directory.isDirectory))
    return directory.absolutePath.toPath()
}
