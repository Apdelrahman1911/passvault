package com.passvault.core.database

import android.content.Context
import androidx.room.Room
import com.passvault.core.database.multivault.VaultStorageSlot
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import kotlinx.coroutines.Dispatchers


/**
 * Creates the database instance for Android.
 */
private fun createDatabase(context: Context, file: File): VaultDatabase {
    return Room.databaseBuilder<VaultDatabase>(context = context, name = file.absolutePath)
        .addVaultMigrations()
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
}

/** Creates the process-wide health gate and its lazily-opened Room database. */
fun createDatabaseBootstrap(context: Context): VaultDatabaseBootstrap =
    createDatabaseBootstrap(context, VaultStorageSlot.Legacy)

fun createDatabaseBootstrap(context: Context, slot: VaultStorageSlot): VaultDatabaseBootstrap {
    val appContext = context.applicationContext
    val root = privateSlotRoot(appContext.filesDir, slot)
    val database = File(root, "passvault.db")
    val noBackupRoot = privateSlotRoot(appContext.noBackupFilesDir, slot)
    return VaultDatabaseBootstrap(
        storage = LocalVaultDatabaseStorage(
            databasePath = database.absolutePath,
            attachmentRootPath = File(noBackupRoot, ATTACHMENT_DIRECTORY).absolutePath,
            databaseRecoveryRootPath = File(root, RECOVERY_DIRECTORY).absolutePath,
            attachmentRecoveryRootPath = File(noBackupRoot, RECOVERY_DIRECTORY).absolutePath,
            diagnosticPath = File(noBackupRoot, DATABASE_DIAGNOSTIC_FILE).absolutePath,
        ),
        databaseFactory = { createDatabase(appContext, database) },
    )
}

private fun privateSlotRoot(parent: File, slot: VaultStorageSlot): File {
    val root = parent.canonicalFile
    val directory = slot.directoryName?.let { File(root, it) } ?: return root
    check(directory.canonicalFile == directory && (directory.mkdir() || directory.isDirectory))
    return directory
}

private const val ATTACHMENT_DIRECTORY = "attachments"
private const val RECOVERY_DIRECTORY = "vault-recovery"
private const val DATABASE_DIAGNOSTIC_FILE = "database-health.events"
