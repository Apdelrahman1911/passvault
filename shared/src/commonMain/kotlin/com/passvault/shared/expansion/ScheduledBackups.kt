@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.shared.expansion

import com.passvault.core.database.backup.BackupContentSink
import com.passvault.core.database.backup.VaultBackupService
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.model.BackupPasswordPolicy
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.security.recovery.EncryptedRecoveryState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

internal enum class BackupCadence(val days: Int) { Daily(1), Weekly(7), Monthly(30) }

internal data class BackupSchedule(
    val enabled: Boolean = false,
    val cadence: BackupCadence = BackupCadence.Weekly,
    val retention: Int = 3,
    val lastRun: Long? = null,
    val lastOutcome: AuditOutcome? = null,
) {
    init {
        require(retention in 1..MAX_BACKUPS)
    }

    fun due(now: Long): Boolean =
        enabled && (lastRun == null || now - lastRun >= cadence.days.days.inWholeMilliseconds)

    companion object {
        const val MAX_BACKUPS = 30
    }
}

/** Retains a backup passphrase only inside VEK-encrypted state. Scope this controller to one vault. */
internal class ScheduledBackupController(
    private val state: EncryptedRecoveryState,
    private val writeBackup: suspend (SensitiveText, BackupContentSink) -> Unit,
    private val matchesMasterPassword: suspend (SensitiveText) -> Boolean,
    private val directory: Path,
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
    private val clock: Clock = Clock.System,
) {
    constructor(
        state: EncryptedRecoveryState,
        backups: VaultBackupService,
        session: VaultSessionManager,
        directory: Path,
        fileSystem: FileSystem = FileSystem.SYSTEM,
        clock: Clock = Clock.System,
    ) : this(
        state, { password, sink -> backups.createBackup(password, sink).getOrThrow() },
        session::matchesMasterPassword, directory, fileSystem, clock,
    )

    private val mutex = Mutex()
    private var lastFailedAt: Long? = null

    suspend fun current(): BackupSchedule = mutex.withLock { read { schedule, _ -> schedule } }

    suspend fun configure(enabled: Boolean, cadence: BackupCadence, retention: Int, password: SensitiveText?) {
        if (enabled && password != null) {
            require(BackupPasswordPolicy.acceptsNew(password) && !matchesMasterPassword(password))
        }
        val replacement = if (enabled) password?.toUtf8ByteArray() else null
        try {
            stateUpdate(enabled, cadence, retention, replacement)
        } finally {
            replacement?.fill(0)
        }
    }

    suspend fun runNow(password: SensitiveText? = null): BackupSchedule = mutex.withLock {
        requireNotNull(read { schedule, saved -> run(schedule, password, saved, onlyIfDue = false) })
    }

    /** Call from an unlocked session scheduler. A locked vault has no lease for the encrypted state. */
    suspend fun runIfDue(): BackupSchedule? = mutex.withLock {
        read { schedule, saved -> run(schedule, null, saved, onlyIfDue = true) }
    }

    private suspend fun stateUpdate(enabled: Boolean, cadence: BackupCadence, retention: Int, bytes: ByteArray?) =
        mutex.withLock {
            state.update { stored ->
                decode(stored) { current, saved ->
                    val password = if (enabled) requireNotNull(bytes ?: saved) else null
                    require(password == null || password.size in 1..MAX_PASSWORD_BYTES)
                    encode(current.copy(enabled = enabled, cadence = cadence, retention = retention), password) to Unit
                }
            }
        }

    private suspend fun run(
        schedule: BackupSchedule,
        password: SensitiveText?,
        saved: ByteArray?,
        onlyIfDue: Boolean,
    ): BackupSchedule? {
        val now = clock.now().toEpochMilliseconds()
        require(now >= 0)
        val inRetryBackoff = lastFailedAt?.let { now - it < RETRY_BACKOFF_MILLIS } == true
        if (onlyIfDue && (!schedule.due(now) || inRetryBackoff)) return null
        val owned = if (password == null) saved?.let(SensitiveText::from) else null
        val result = try {
            publish(requireNotNull(password ?: owned), schedule.retention, now)
        } finally {
            owned?.clear()
        }
        val updated = if (result == AuditOutcome.Succeeded) {
            lastFailedAt = null
            schedule.copy(lastRun = now, lastOutcome = result)
        } else {
            lastFailedAt = now
            schedule.copy(lastOutcome = result)
        }
        state.update { encode(updated, saved) to Unit }
        return updated
    }

    @Suppress("TooGenericExceptionCaught") // Report filesystems and backup failures through the same redacted outcome.
    private suspend fun publish(password: SensitiveText, retention: Int, now: Long): AuditOutcome =
        withContext(Dispatchers.Default) {
            try {
                val target = directory / "$now-${Uuid.random()}.pvbackup"
                fileSystem.createDirectories(directory)
                val sink = ScheduledBackupSink(fileSystem, target)
                try {
                    writeBackup(password, sink)
                    check(sink.committed)
                    prune(target, retention)
                } finally {
                    sink.abort()
                }
                AuditOutcome.Succeeded
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                AuditOutcome.Failed
            }
        }

    private fun prune(published: Path, retention: Int) {
        fileSystem.list(directory).asSequence()
            .filter { it != published && BACKUP_NAME.matches(it.name) }
            .filter {
                val metadata = fileSystem.metadata(it)
                metadata.isRegularFile && metadata.symlinkTarget == null
            }
            .sortedByDescending { it.name.substringBefore('-').toLong() }
            .drop(retention - 1)
            .forEach { fileSystem.delete(it) }
    }

    private suspend inline fun <T> read(block: (BackupSchedule, ByteArray?) -> T): T {
        val stored = state.read()
        return try {
            decode(stored, block)
        } finally {
            stored?.fill(0)
        }
    }

    private companion object {
        const val MAX_PASSWORD_BYTES = 4096
        const val RETRY_BACKOFF_MILLIS = 15L * 60_000L
        val BACKUP_NAME = Regex("[0-9]{1,19}-[0-9a-f-]{36}\\.pvbackup")
    }
}

private inline fun <T> decode(stored: ByteArray?, block: (BackupSchedule, ByteArray?) -> T): T {
    if (stored == null) return block(BackupSchedule(), null)
    val end = stored.indexOf(10.toByte())
    require(end in 1..128 && stored.size - end - 1 <= 4096)
    val fields = stored.decodeToString(endIndex = end).split('|')
    require(fields.size == 6 && fields.first() == "PVB1")
    val schedule = BackupSchedule(
        fields[1].toBooleanStrict(),
        BackupCadence.valueOf(fields[2]),
        fields[3].toInt(),
        fields[4].toLongOrNull(),
        fields[5].takeIf(String::isNotEmpty)?.let(AuditOutcome::valueOf),
    )
    val password = stored.takeIf { end < it.lastIndex }?.copyOfRange(end + 1, stored.size)
    return try {
        require(schedule.enabled == (password != null))
        block(schedule, password)
    } finally {
        password?.fill(0)
    }
}

private fun encode(schedule: BackupSchedule, password: ByteArray?): ByteArray {
    val header = "PVB1|${schedule.enabled}|${schedule.cadence.name}|${schedule.retention}|" +
        "${schedule.lastRun ?: ""}|${schedule.lastOutcome?.name.orEmpty()}\n"
    val bytes = header.encodeToByteArray()
    return if (password == null) bytes else bytes + password
}

private class ScheduledBackupSink(
    private val fileSystem: FileSystem,
    private val target: Path,
) : BackupContentSink {
    private val temporary = requireNotNull(target.parent) / (target.name + ".pending")
    private val handle = fileSystem.openReadWrite(temporary, mustCreate = true)
    private var offset = 0L
    private var closed = false
    var committed = false
        private set

    override suspend fun write(buffer: ByteArray, byteCount: Int) {
        handle.write(offset, buffer, 0, byteCount)
        offset += byteCount
    }

    override suspend fun commit() {
        handle.flush()
        close()
        fileSystem.atomicMove(temporary, target)
        committed = true
    }

    override suspend fun abort() {
        try {
            close()
        } finally {
            if (!committed) fileSystem.delete(temporary)
        }
    }

    private fun close() {
        if (!closed) {
            closed = true
            handle.close()
        }
    }
}


/** Run in the provider's unlocked session scope so lock cancels the schedule worker. */
@Suppress("TooGenericExceptionCaught") // A failed run can be retried without disabling other session capabilities.
internal suspend fun monitorScheduledBackups(services: LiveExpansionPanels) {
    val controller = services.backups ?: return
    while (true) {
        services.requireCurrent()
        try {
            controller.runIfDue()?.lastOutcome?.let { services.audit?.record(ExpansionEvent.Backup, it) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // The schedule remains available to retry from the panel.
        }
        delay(1.minutes)
    }
}
