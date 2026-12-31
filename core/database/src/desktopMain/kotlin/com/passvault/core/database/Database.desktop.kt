package com.passvault.core.database

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.passvault.core.database.multivault.VaultStorageSlot
import com.passvault.desktop.security.createOrHardenPrivateDesktopDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission


/**
 * Gets the desktop database file location shipped by the first release.
 * Changing this path requires an explicit, transactional migration.
 */
private fun getDatabaseFile(slot: VaultStorageSlot, appDataPath: Path): File {
    val resolvedAppDataPath = createOrHardenPrivateDesktopDirectory(appDataPath)

    // SQLite's NOFOLLOW open mode rejects a path when any component is a symbolic link. Resolve
    // trusted ancestors after proving the application directory itself is not a link.
    val root = slot.directoryName?.let { createOrHardenPrivateDesktopDirectory(resolvedAppDataPath.resolve(it)) }
        ?: resolvedAppDataPath
    val databasePath = root.resolve("vault.db")
    DATABASE_FILE_SUFFIXES.forEach { suffix ->
        check(!Files.isSymbolicLink(Path.of(databasePath.toString() + suffix))) {
            "PassVault's database files must not be symbolic links"
        }
    }
    return databasePath.toFile()
}

/**
 * Creates the database instance for Desktop with WAL mode and a multi-process busy timeout so
 * concurrent Desktop GUI and headless MCP/CLI processes share vault.db safely.
 */
private fun createDatabase(path: Path): VaultDatabase {
    return Room.databaseBuilder<VaultDatabase>(name = path.toString())
        .addVaultMigrations()
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        .setDriver(ConfiguringSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
}

private class ConfiguringSQLiteDriver(
    private val delegate: SQLiteDriver = BundledSQLiteDriver(),
) : SQLiteDriver by delegate {
    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        var configured = false
        try {
            connection.prepare("PRAGMA busy_timeout = $DESKTOP_SQLITE_BUSY_TIMEOUT_MS").use { it.step() }
            connection.prepare("PRAGMA synchronous = NORMAL").use { it.step() }
            configured = true
            return connection
        } finally {
            if (!configured) runCatching { connection.close() }
        }
    }
}

/** Creates the process-wide health gate and its lazily-opened Room database. */
fun createDatabaseBootstrap(): VaultDatabaseBootstrap = createDatabaseBootstrap(VaultStorageSlot.Legacy)

fun createDatabaseBootstrap(slot: VaultStorageSlot): VaultDatabaseBootstrap =
    createDatabaseBootstrap(slot, Path.of(System.getProperty("user.home"), ".passvault"))

fun createDatabaseBootstrap(slot: VaultStorageSlot, appDataDirectory: Path): VaultDatabaseBootstrap {
    val database = getDatabaseFile(slot, appDataDirectory).toPath()
    val appDataPath = requireNotNull(database.parent)
    val recoveryRoot = appDataPath.resolve(RECOVERY_DIRECTORY)
    return VaultDatabaseBootstrap(
        storage = LocalVaultDatabaseStorage(
            databasePath = database.toString(),
            attachmentRootPath = appDataPath.resolve(ATTACHMENT_DIRECTORY).toString(),
            databaseRecoveryRootPath = recoveryRoot.toString(),
            attachmentRecoveryRootPath = recoveryRoot.toString(),
            diagnosticPath = appDataPath.resolve(DATABASE_DIAGNOSTIC_FILE).toString(),
            protectPath = ::hardenRecoveryPath,
        ),
        databaseFactory = { createDatabase(database) },
    )
}

private fun hardenRecoveryPath(rawPath: String) {
    val path = Path.of(rawPath)
    val permissions = if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )
    } else {
        setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
        )
    }
    Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
        ?.setPermissions(permissions)
}

private val DATABASE_FILE_SUFFIXES = listOf("", "-wal", "-shm", "-journal")
private const val ATTACHMENT_DIRECTORY = "attachments"
private const val RECOVERY_DIRECTORY = "recovery"
private const val DATABASE_DIAGNOSTIC_FILE = "database-health.events"
private const val DESKTOP_SQLITE_BUSY_TIMEOUT_MS = 10_000
