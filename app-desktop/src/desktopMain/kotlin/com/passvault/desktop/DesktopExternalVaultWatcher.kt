package com.passvault.desktop

import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.queryDataVersion
import com.passvault.shared.di.LEGACY_VAULT_HANDLE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.util.concurrent.TimeUnit

/**
 * Watches the active Desktop vault directory for external SQLite WAL commits (such as headless
 * MCP or CLI writes) using a filesystem [java.nio.file.WatchService] combined with SQLite's
 * `PRAGMA data_version`, invoking [onExternalChange] only when another process commits.
 */
internal object DesktopExternalVaultWatcher {
    private const val WATCH_POLL_MILLIS = 1_500L
    private const val DEBOUNCE_MILLIS = 250L
    private val WATCHED_NAMES = setOf("vault.db", "vault.db-wal", "vault.db-shm")

    fun resolveSlotDirectory(handle: String): Path {
        val root = Path.of(System.getProperty("user.home"), ".passvault")
        return if (handle == LEGACY_VAULT_HANDLE) root else root.resolve("vault-$handle")
    }

    @Suppress("TooGenericExceptionCaught") // External watch loops must recover cleanly from transient FS/SQLite errors.
    suspend fun watch(
        slotDirectory: Path,
        database: VaultDatabase,
        onExternalChange: () -> Unit,
    ) = withContext(Dispatchers.IO) {
        var lastVersion = runCatching { database.queryDataVersion() }.getOrNull()
        val watchService = runCatching {
            if (Files.isDirectory(slotDirectory)) {
                FileSystems.getDefault().newWatchService().also { ws ->
                    slotDirectory.register(
                        ws,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        StandardWatchEventKinds.ENTRY_DELETE,
                    )
                }
            } else {
                null
            }
        }.getOrNull()

        try {
            while (currentCoroutineContext().isActive) {
                val triggered = awaitWatchOrTimeout(watchService)
                if (triggered) delay(DEBOUNCE_MILLIS)
                val currentVersion = try {
                    database.queryDataVersion()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    continue
                }
                if (lastVersion != null && currentVersion != lastVersion) {
                    lastVersion = currentVersion
                    onExternalChange()
                } else if (lastVersion == null) {
                    lastVersion = currentVersion
                }
            }
        } finally {
            runCatching { watchService?.close() }
        }
    }

    private suspend fun awaitWatchOrTimeout(watchService: java.nio.file.WatchService?): Boolean {
        val relevant = if (watchService == null) {
            delay(WATCH_POLL_MILLIS)
            false
        } else {
            val key = watchService.poll(WATCH_POLL_MILLIS, TimeUnit.MILLISECONDS)
            if (key == null) {
                false
            } else {
                val matched = key.pollEvents().any { event ->
                    val name = (event.context() as? Path)?.fileName?.toString()
                    name == null || name in WATCHED_NAMES
                }
                key.reset()
                matched
            }
        }
        return relevant
    }
}
