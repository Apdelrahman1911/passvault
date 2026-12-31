@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.core.database.backup

import androidx.room.deferredTransaction
import androidx.room.immediateTransaction
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.attachment.AttachmentBlobStore
import com.passvault.core.database.attachment.AttachmentContainerCodec
import com.passvault.core.database.attachment.AttachmentContentBinding
import com.passvault.core.database.attachment.AttachmentLifecycleManager
import com.passvault.core.database.attachment.AttachmentStorageFullException
import com.passvault.core.database.dao.VaultBackupDao
import com.passvault.core.database.item.SyncCheckpointTable
import com.passvault.core.database.mcp.McpTokenSlotTable
import com.passvault.core.database.entity.AttachmentRecordEntity
import com.passvault.core.domain.model.BackupPasswordPolicy
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.AttachmentContentSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.BufferedSink
import okio.HashingSource
import okio.buffer
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Authenticated, row-streaming backup implementation for format version 2. */
@Suppress("LargeClass") // The class owns one ordered wire protocol and its symmetric two-pass state machine.
internal class VaultBackupV2Service(
    private val formatVersion: Int = 2,
    private val passkeyAdapter: PortablePasskeyBackupAdapter? = null,
    private val backupDao: VaultBackupDao,
    private val database: VaultDatabase,
    private val cryptoEngine: CryptoEngine,
    private val sessionManager: com.passvault.core.database.repository.VaultSessionManager,
    private val blobStore: AttachmentBlobStore,
    private val attachmentLifecycleManager: AttachmentLifecycleManager,
    private val newValidator: (BackupStreamManifest) -> BackupStreamValidator,
    private val activateRestore: suspend (
        referencedAttachmentPaths: Set<String>,
        replaceVault: suspend () -> Unit,
    ) -> Boolean,
) {
    private val v3 = VaultBackupV3Service(database.itemEnvelopeDao(), passkeyAdapter)
    private val freshnessAnchor = BackupGenerationAnchor(database)
    private val attachmentCodec = AttachmentContainerCodec(blobStore, cryptoEngine)

    suspend fun create(
        password: SensitiveText,
        sink: BackupContentSink,
        onProgress: (Int) -> Unit,
    ): Result<VaultBackupService.BackupInspection> {
        if (!BackupPasswordPolicy.acceptsNew(password)) {
            return rejectInvalidPassword(sink)
        }
        var writer: BackupV2Writer? = null
        var committed = false
        val result = try {
            val inspection = attachmentLifecycleManager.withStableAttachments {
                sessionManager.withUnlockedSession { vek ->
                    if (formatVersion == 2) check(!backupDao.hasItemEnvelopes())
                    writer = BackupV2Writer.create(sink, password, cryptoEngine, formatVersion)
                    val activeWriter = requireNotNull(writer)
                    val vault = requireNotNull(backupDao.getVaultMetadata()).vaultId
                    val freshness = BackupFreshness(
                        vault, freshnessAnchor.advance(vault), Clock.System.now().toEpochMilliseconds(),
                    )
                    val (validated, keyOrder) = writeSnapshotMetadata(activeWriter, freshness, onProgress)
                    var totalObjectBytes = 0L
                    val progress = AttachmentProgress(validated.manifest, onProgress)
                    var managedIndex = 0
                    forEachManagedAttachment(keyOrder) { attachment ->
                        val expectedId = requireNotNull(validated.managedAttachmentIds.getOrNull(managedIndex))
                        totalObjectBytes += writeValidatedAttachment(
                            activeWriter, attachment, expectedId, vek, progress,
                        )
                        managedIndex++
                    }
                    require(managedIndex == validated.manifest.managedAttachmentCount)
                    validated.manifest.managedAttachmentObjectBytes?.let { expectedBytes ->
                        require(totalObjectBytes == expectedBytes)
                    }
                    val finalPayload = finalPayload(
                        recordCountBeforeFinal = activeWriter.nextRecordIndex(),
                        managedAttachmentCount = managedIndex,
                        totalObjectBytes = totalObjectBytes,
                    )
                    try {
                        activeWriter.writeRecord(BackupRecordType.FINAL, finalPayload)
                    } finally {
                        cryptoEngine.secureWipe(finalPayload)
                    }
                    validated.manifest.toInspection(passkeys = validated.passkeys)
                }
            }
            sink.commit()
            committed = true
            Result.success(inspection)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Result.failure(IllegalStateException("The encrypted backup could not be created"))
        } finally {
            writer?.clear()
            if (!committed) withContext(NonCancellable) { runCatching { sink.abort() } }
        }
        return result.onSuccess { runCatching { onProgress(100) } }
    }

    suspend fun inspectAfterMagic(
        source: BackupContentSource,
        password: SensitiveText,
        magic: ByteArray,
    ): Result<VaultBackupService.BackupInspection> {
        var reader: BackupV2Reader? = null
        return try {
            reader = BackupV2Reader.createAfterMagic(source, password, cryptoEngine, magic)
            val firstPass = sessionManager.withUnlockedSession {
                parseCompleteBackup(
                    reader = requireNotNull(reader),
                    stageObjects = false,
                    stagedPaths = mutableMapOf(),
                    onProgress = {},
                )
            }
            cryptoEngine.secureWipe(firstPass.metadataTranscript)
            Result.success(firstPass.validated.manifest.toInspection(
                passkeys = firstPass.validated.passkeys, vaultId = firstPass.vaultId,
            ))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Result.failure(IllegalArgumentException(BACKUP_INVALID_MESSAGE))
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    val activeReader = reader
                    if (activeReader == null) source.close() else activeReader.close()
                }
            }
        }
    }

    suspend fun restoreAfterMagic(
        source: BackupContentSource,
        password: SensitiveText,
        magic: ByteArray,
        onProgress: (Int) -> Unit,
    ): Result<VaultBackupService.BackupInspection> {
        var reader: BackupV2Reader? = null
        val stagedPaths = mutableMapOf<String, String>()
        var committed = false
        var firstTranscript: ByteArray? = null
        val result = try {
            attachmentLifecycleManager.withStableAttachments {
                reader = BackupV2Reader.createAfterMagic(source, password, cryptoEngine, magic)
                val firstPass = sessionManager.withUnlockedSession {
                    parseCompleteBackup(
                        reader = requireNotNull(reader),
                        stageObjects = true,
                        stagedPaths = stagedPaths,
                        onProgress = onProgress,
                    )
                }
                firstTranscript = firstPass.metadataTranscript
                requireNotNull(reader).close()
                reader = null
                source.rewind()
                val replayMagic = readMagic(source)
                reader = BackupV2Reader.createAfterMagic(source, password, cryptoEngine, replayMagic)
                val replayReader = requireNotNull(reader)
                val replayManifest = readManifest(replayReader)
                require(replayManifest == firstPass.validated.manifest)

                val attachmentCleanupSucceeded = activateRestoredVault(
                    replayReader = replayReader,
                    replayManifest = replayManifest,
                    expectedTranscript = requireNotNull(firstTranscript),
                    stagedPaths = stagedPaths,
                ) { committed = true }
                Result.success(firstPass.validated.manifest.toRestoreInspection(
                    attachmentCleanupSucceeded, firstPass.validated.passkeys, firstPass.vaultId,
                ))
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: BackupInsufficientStorageException) {
            Result.failure(error)
        } catch (error: AttachmentStorageFullException) {
            Result.failure(insufficientStorageFailure(error))
        } catch (_: Exception) {
            Result.failure(IllegalStateException(BACKUP_RESTORE_FAILED_MESSAGE))
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    val activeReader = reader
                    if (activeReader == null) source.close() else activeReader.close()
                }
                if (!committed) {
                    removeAbandonedStagedObjects(stagedPaths.values)
                }
                firstTranscript?.let(cryptoEngine::secureWipe)
            }
        }
        return result.onSuccess { runCatching { onProgress(100) } }
    }

    private suspend fun rejectInvalidPassword(
        sink: BackupContentSink,
    ): Result<VaultBackupService.BackupInspection> {
        withContext(NonCancellable) { runCatching { sink.abort() } }
        return Result.failure(IllegalArgumentException("Backup password length is invalid"))
    }

    private suspend fun activateRestoredVault(
        replayReader: BackupV2Reader,
        replayManifest: BackupStreamManifest,
        expectedTranscript: ByteArray,
        stagedPaths: Map<String, String>,
        onCommitted: () -> Unit,
    ): Boolean {
        return activateRestore(stagedPaths.values.toSet()) {
            database.useWriterConnection { connection ->
                withContext(NonCancellable) {
                    connection.immediateTransaction {
                        clearVaultTables()
                        SyncCheckpointTable.clear(connection)
                        McpTokenSlotTable.clear(connection)
                        replayMetadataIntoRoom(
                            reader = replayReader,
                            manifest = replayManifest,
                            expectedTranscript = expectedTranscript,
                            stagedPaths = stagedPaths,
                        )
                        replayManifest.freshness?.let { freshnessAnchor.advance(it.vaultId, it.generation) }
                    }
                    onCommitted()
                }
            }
        }
    }

    private suspend fun removeAbandonedStagedObjects(stagedPaths: Collection<String>) {
        // Cleanup must not rely only on an in-memory flag. Treat Room as the
        // source of truth and never delete a path that a committed row can reach.
        val referencedPaths = runCatching {
            backupDao.getAttachmentStoragePaths().toHashSet()
        }.getOrNull() ?: return
        stagedPaths.forEach { path ->
            if (path !in referencedPaths) runCatching { blobStore.delete(path) }
        }
    }

    private suspend fun writeSnapshotMetadata(
        writer: BackupV2Writer,
        freshness: BackupFreshness,
        onProgress: (Int) -> Unit,
    ): Pair<ValidatedBackupStream, BackupDatabaseTextOrder> = database.useReaderConnection { connection ->
        connection.deferredTransaction {
            // BINARY compares bytes in the database's actual encoding, not
            // necessarily Kotlin's UTF-16 String order. Keep this export-local.
            val order = connection.usePrepared("PRAGMA encoding") { statement ->
                require(statement.step()) { "Database encoding is missing" }
                val selected = BackupDatabaseTextOrder.fromPragma(statement.getText(0))
                require(!statement.step()) { "Database encoding is ambiguous" }
                selected
            }
            writeMetadataStream(writer, order, freshness, onProgress) to order
        }
    }

    private suspend fun writeMetadataStream(
        writer: BackupV2Writer,
        keyOrder: BackupDatabaseTextOrder,
        freshness: BackupFreshness,
        onProgress: (Int) -> Unit,
    ): ValidatedBackupStream {
        val manifest = readDatabaseManifest(keyOrder).copy(
            metadataSchemaVersion = FRESHNESS_METADATA_SCHEMA_VERSION,
            freshness = freshness,
        )
        val validator = newValidator(manifest)
        val manifestBytes = BackupEntityBinaryCodec.encodeManifest(manifest)
        try {
            writer.writeRecord(BackupRecordType.MANIFEST, manifestBytes)
        } finally {
            cryptoEngine.secureWipe(manifestBytes)
        }

        val metadata = requireNotNull(backupDao.getVaultMetadata()) { "Vault metadata is missing" }
            .copy(entryCount = manifest.credentialCount)
        check(metadata.vaultId == freshness.vaultId)
        writeMetadataValue(writer, validator, BackupMetadataValue.Metadata(metadata))
        keyOrder.emitSingleKeyPages(
            limit = SMALL_PAGE_ROWS,
            fetch = backupDao::getFolderPage,
            key = { it.id },
        ) { writeMetadataValue(writer, validator, BackupMetadataValue.Folder(it)) }
        keyOrder.emitSingleKeyPages(
            limit = SMALL_PAGE_ROWS,
            fetch = backupDao::getTagPage,
            key = { it.id },
        ) { writeMetadataValue(writer, validator, BackupMetadataValue.Tag(it)) }
        keyOrder.emitSingleKeyPages(
            limit = LARGE_VALUE_PAGE_ROWS,
            fetch = backupDao::getCredentialPage,
            key = { it.id },
        ) { writeMetadataValue(writer, validator, BackupMetadataValue.Credential(it)) }
        keyOrder.emitSingleKeyPages(
            limit = REFERENCE_PAGE_ROWS,
            fetch = backupDao::getCanonicalCredentialFolderReferencePage,
            key = { it.credentialId },
        ) { writeMetadataValue(writer, validator, BackupMetadataValue.CredentialFolderReference(it)) }
        keyOrder.emitCompositeKeyPages(
            limit = REFERENCE_PAGE_ROWS,
            fetch = backupDao::getCredentialTagReferencePage,
            firstKey = { it.credentialId },
            secondKey = { it.tagId },
        ) { writeMetadataValue(writer, validator, BackupMetadataValue.CredentialTagReference(it)) }
        keyOrder.emitSingleKeyPages(
            limit = LARGE_VALUE_PAGE_ROWS,
            fetch = backupDao::getAttachmentPage,
            key = { it.id },
        ) { writeMetadataValue(writer, validator, BackupMetadataValue.Attachment(it)) }
        keyOrder.emitCompositeKeyPages(
            limit = LARGE_VALUE_PAGE_ROWS,
            fetch = backupDao::getPasswordHistoryPage,
            firstKey = { it.credentialId },
            secondKey = { it.id },
        ) { writeMetadataValue(writer, validator, BackupMetadataValue.PasswordHistory(it)) }

        val passkeys = writeExtensions(writer, keyOrder, validator)
        val validated = validator.finish().copy(passkeys = passkeys)
        writer.writeRecord(BackupRecordType.METADATA_END, EMPTY_RECORD)
        onProgress(20)
        return validated
    }

    private suspend fun writeExtensions(
        writer: BackupV2Writer, order: BackupDatabaseTextOrder, validator: BackupStreamValidator,
    ): PasskeyBackupCounts {
        check(!backupDao.hasPasskeys() || (writer.version == 3 && passkeyAdapter != null))
        if (writer.version == 3) return v3.write(writer, order, validator.typedAnchorIds)
        check(!backupDao.hasItemEnvelopes())
        check((passkeyAdapter?.counts() ?: PasskeyBackupCounts()) == PasskeyBackupCounts())
        return PasskeyBackupCounts()
    }

    private suspend fun writeMetadataValue(
        writer: BackupV2Writer,
        validator: BackupStreamValidator,
        value: BackupMetadataValue,
    ) {
        var encoded: ByteArray? = null
        try {
            validator.accept(value)
            encoded = BackupEntityBinaryCodec.encode(value, validator.manifest.metadataSchemaVersion)
            writer.writeRecord(value.recordType, encoded)
        } finally {
            encoded?.let(cryptoEngine::secureWipe)
            value.clear()
        }
    }

    private suspend fun parseCompleteBackup(
        reader: BackupV2Reader,
        stageObjects: Boolean,
        stagedPaths: MutableMap<String, String>,
        onProgress: (Int) -> Unit,
    ): FirstPass {
        val manifest = readManifest(reader)
        val validator = newValidator(manifest)
        val (validated, snapshotVault) = readAuthenticatedMetadata(reader, validator, stageObjects)
        val transcript = reader.metadataTranscript()
        var completed = false
        try {
            onProgress(20)
            var totalObjectBytes = 0L
            val progress = AttachmentProgress(validated.manifest, onProgress)
            var remainingObjectBytes = validated.manifest.managedAttachmentObjectBytes
            if (stageObjects && remainingObjectBytes != null && validated.managedAttachmentIds.isNotEmpty()) {
                // Reject before the first object write, then repeat immediately before each object
                // because filesystem capacity can change while a restore is in progress.
                requireRestoreCapacity(remainingObjectBytes)
            }
            validated.managedAttachmentIds.forEach { attachmentId ->
                val newPath = if (stageObjects) randomObjectPath() else null
                if (newPath != null) stagedPaths[attachmentId] = newPath
                val objectBytes = readAttachment(reader, attachmentId, newPath, progress) { declaredBytes ->
                    val requiredObjectBytes = remainingObjectBytes?.also { remaining ->
                        require(declaredBytes <= remaining)
                    } ?: declaredBytes
                    requireRestoreCapacity(requiredObjectBytes)
                }
                totalObjectBytes += objectBytes
                remainingObjectBytes = remainingObjectBytes?.minus(objectBytes)
            }
            remainingObjectBytes?.let { require(it == 0L) }
            val finalRecord = reader.readRecord(BackupRecordType.FINAL)
            try {
                validateFinalPayload(
                    bytes = finalRecord.plaintext,
                    expectedRecordIndex = finalRecord.index,
                    managedAttachmentCount = validated.manifest.managedAttachmentCount,
                    totalObjectBytes = totalObjectBytes,
                )
            } finally {
                cryptoEngine.secureWipe(finalRecord.plaintext)
            }
            reader.requireExhausted()
            completed = true
            return FirstPass(validated, transcript, snapshotVault)
        } finally {
            if (!completed) cryptoEngine.secureWipe(transcript)
        }
    }

    private suspend fun readAuthenticatedMetadata(
        reader: BackupV2Reader, validator: BackupStreamValidator, stageObjects: Boolean,
    ): Pair<ValidatedBackupStream, String> {
        var vaultId: String? = null
        readMetadataRows(reader, validator.manifest, validator) { value ->
            if (value is BackupMetadataValue.Metadata) vaultId = value.value.vaultId
        }
        val snapshotVault = requireNotNull(vaultId)
        require(validator.manifest.freshness?.vaultId?.let { it == snapshotVault } != false)
        val passkeys = if (reader.version == 3) {
            v3.read(reader, validator.typedAnchorIds, insert = false)
        } else PasskeyBackupCounts()
        if (stageObjects && passkeys.eligibleSoftware > 0) requireNotNull(passkeyAdapter)
        readMetadataEnd(reader)
        val validated = validator.finish().copy(passkeys = passkeys)
        return validated to snapshotVault
    }

    private suspend fun replayMetadataIntoRoom(
        reader: BackupV2Reader,
        manifest: BackupStreamManifest,
        expectedTranscript: ByteArray,
        stagedPaths: Map<String, String>,
    ) {
        val validator = newValidator(manifest)
        readMetadataRows(reader, manifest, validator) { value ->
            insertMetadataValue(value, stagedPaths)
        }
        if (reader.version == 3) v3.read(reader, validator.typedAnchorIds, insert = true)
        readMetadataEnd(reader)
        validator.finish()
        val replayTranscript = reader.metadataTranscript()
        try {
            require(cryptoEngine.constantTimeEquals(expectedTranscript, replayTranscript))
        } finally {
            cryptoEngine.secureWipe(replayTranscript)
        }
    }

    private suspend fun readManifest(reader: BackupV2Reader): BackupStreamManifest {
        val record = reader.readRecord(
            BackupRecordType.MANIFEST,
            includeInMetadataTranscript = true,
        )
        return try {
            BackupEntityBinaryCodec.decodeManifest(record.plaintext)
        } finally {
            cryptoEngine.secureWipe(record.plaintext)
        }
    }

    private suspend fun readMetadataRows(
        reader: BackupV2Reader,
        manifest: BackupStreamManifest,
        validator: BackupStreamValidator,
        consumer: (suspend (BackupMetadataValue) -> Unit)?,
    ) {
        readTypedValues(reader, BackupRecordType.METADATA, 1, validator, consumer)
        readTypedValues(reader, BackupRecordType.FOLDER, manifest.folderCount, validator, consumer)
        readTypedValues(reader, BackupRecordType.TAG, manifest.tagCount, validator, consumer)
        readTypedValues(reader, BackupRecordType.CREDENTIAL, manifest.credentialCount, validator, consumer)
        readTypedValues(
            reader,
            BackupRecordType.CREDENTIAL_FOLDER_REFERENCE,
            manifest.credentialFolderReferenceCount,
            validator,
            consumer,
        )
        readTypedValues(
            reader,
            BackupRecordType.CREDENTIAL_TAG_REFERENCE,
            manifest.credentialTagReferenceCount,
            validator,
            consumer,
        )
        readTypedValues(reader, BackupRecordType.ATTACHMENT, manifest.attachmentCount, validator, consumer)
        readTypedValues(
            reader,
            BackupRecordType.PASSWORD_HISTORY,
            manifest.passwordHistoryCount,
            validator,
            consumer,
        )
    }

    private suspend fun readTypedValues(
        reader: BackupV2Reader,
        type: Int,
        count: Int,
        validator: BackupStreamValidator,
        consumer: (suspend (BackupMetadataValue) -> Unit)?,
    ) {
        repeat(count) {
            val record = reader.readRecord(type, includeInMetadataTranscript = true)
            var value: BackupMetadataValue? = null
            try {
                value = BackupEntityBinaryCodec.decode(
                    type,
                    record.plaintext,
                    validator.manifest.metadataSchemaVersion,
                )
                validator.accept(value)
                consumer?.invoke(value)
            } finally {
                value?.clear()
                cryptoEngine.secureWipe(record.plaintext)
            }
        }
    }

    private suspend fun readMetadataEnd(reader: BackupV2Reader) {
        val record = reader.readRecord(BackupRecordType.METADATA_END, includeInMetadataTranscript = true)
        try {
            require(record.plaintext.isEmpty())
        } finally {
            cryptoEngine.secureWipe(record.plaintext)
        }
    }

    private suspend fun insertMetadataValue(
        value: BackupMetadataValue,
        stagedPaths: Map<String, String>,
    ) {
        when (value) {
            is BackupMetadataValue.Metadata -> backupDao.insertVaultMetadata(value.value)
            is BackupMetadataValue.Folder -> backupDao.insertFolders(listOf(value.value))
            is BackupMetadataValue.Tag -> backupDao.insertTags(listOf(value.value))
            is BackupMetadataValue.Credential -> backupDao.insertCredentials(listOf(value.value))
            is BackupMetadataValue.CredentialFolderReference ->
                backupDao.insertCredentialFolderReferences(listOf(value.value))
            is BackupMetadataValue.CredentialTagReference ->
                backupDao.insertCredentialTagReferences(listOf(value.value))
            is BackupMetadataValue.Attachment -> {
                val entity = if (value.value.storageState == AttachmentRecordEntity.STORAGE_STATE_READY) {
                    value.value.copy(
                        storagePath = requireNotNull(stagedPaths[value.value.id]) {
                            "The staged attachment object is missing"
                        },
                    )
                } else {
                    value.value
                }
                backupDao.insertAttachments(listOf(entity))
            }
            is BackupMetadataValue.PasswordHistory ->
                backupDao.insertPasswordHistory(listOf(value.value))
        }
    }

    private suspend fun clearVaultTables() {
        backupDao.deleteCredentialFolderReferences()
        backupDao.deleteCredentialTagReferences()
        backupDao.deletePasswordHistory()
        backupDao.deleteAttachments()
        backupDao.deleteCredentials()
        backupDao.deleteFolders()
        backupDao.deleteTags()
        backupDao.deleteVaultMetadata()
        backupDao.deleteMigrationState()
        backupDao.deleteCurrentVersionInfo()
        passkeyAdapter?.clearPortableRecords()
        backupDao.deletePasskeys()
        backupDao.deleteItemTemplates()
        backupDao.deleteCorruptionLogs()
    }

    private suspend fun readDatabaseManifest(keyOrder: BackupDatabaseTextOrder) = BackupStreamManifest(
        credentialCount = backupDao.getCredentialCount(),
        folderCount = backupDao.getFolderCount(),
        tagCount = backupDao.getTagCount(),
        credentialFolderReferenceCount = backupDao.getCanonicalCredentialFolderReferenceCount(),
        credentialTagReferenceCount = backupDao.getCredentialTagReferenceCount(),
        attachmentCount = backupDao.getAttachmentCount(),
        managedAttachmentCount = backupDao.getManagedAttachmentCount(),
        passwordHistoryCount = backupDao.getPasswordHistoryCount(),
        managedAttachmentObjectBytes = readManagedAttachmentObjectBytes(keyOrder),
    )

    private suspend fun readManagedAttachmentObjectBytes(keyOrder: BackupDatabaseTextOrder): Long {
        var totalBytes = 0L
        forEachManagedAttachment(keyOrder) { attachment ->
            try {
                val objectBytes = blobStore.read(
                    attachment.storagePath,
                    AttachmentContainerCodec.MAX_ENCRYPTED_OBJECT_BYTES,
                ) { _, fileSize -> fileSize }
                require(totalBytes <= BackupLimits.MAX_BACKUP_BYTES - objectBytes)
                totalBytes += objectBytes
            } finally {
                BackupMetadataValue.Attachment(attachment).clear()
            }
        }
        return totalBytes
    }

    private suspend fun forEachManagedAttachment(
        keyOrder: BackupDatabaseTextOrder,
        block: suspend (AttachmentRecordEntity) -> Unit,
    ) {
        keyOrder.emitSingleKeyPages(
            limit = LARGE_VALUE_PAGE_ROWS,
            fetch = backupDao::getManagedAttachmentPage,
            key = { it.id },
            block = block,
        )
    }

    private suspend fun writeAttachment(
        writer: BackupV2Writer,
        attachment: AttachmentRecordEntity,
        progress: AttachmentProgress,
    ): WrittenAttachment = blobStore.read(
        attachment.storagePath,
        AttachmentContainerCodec.MAX_ENCRYPTED_OBJECT_BYTES,
    ) { source, fileSize ->
        val hashingSource = HashingSource.sha256(source)
        val copiedSource = hashingSource.buffer()
        val start = attachmentStartPayload(attachment.id, fileSize)
        try {
            writer.writeRecord(BackupRecordType.ATTACHMENT_START, start)
        } finally {
            cryptoEngine.secureWipe(start)
        }
        val chunk = ByteArray(BackupLimits.RECORD_PLAINTEXT_BYTES)
        val budget = AttachmentContentRecordBudget(fileSize)
        try {
            while (!budget.isComplete) {
                budget.requireRecordAvailable()
                val requested = minOf(chunk.size.toLong(), fileSize - budget.consumedBytes).toInt()
                val count = copiedSource.read(chunk, 0, requested)
                require(count in 1..requested)
                budget.accept(count)
                val ownedChunk = chunk.copyOf(count)
                try {
                    writer.writeRecord(BackupRecordType.ATTACHMENT_CONTENT, ownedChunk)
                    progress.advance(count, budget.consumedBytes, fileSize)
                } finally {
                    cryptoEngine.secureWipe(ownedChunk)
                }
            }
            require(copiedSource.exhausted())
            val end = attachmentEndPayload(
                attachmentId = attachment.id,
                totalBytes = budget.consumedBytes,
                chunkCount = budget.consumedRecords,
            )
            try {
                writer.writeRecord(BackupRecordType.ATTACHMENT_END, end)
            } finally {
                cryptoEngine.secureWipe(end)
            }
            WrittenAttachment(
                byteCount = budget.consumedBytes,
                fingerprint = hashingSource.hash.toByteArray(),
            )
        } finally {
            cryptoEngine.secureWipe(chunk)
        }
    }

    private suspend fun writeValidatedAttachment(
        writer: BackupV2Writer,
        attachment: AttachmentRecordEntity,
        expectedId: String,
        vek: ByteArray,
        progress: AttachmentProgress,
    ): Long {
        require(attachment.id == expectedId)
        var authenticatedFingerprint: ByteArray? = null
        var writtenAttachment: WrittenAttachment? = null
        return try {
            authenticatedFingerprint = verifyManagedAttachment(attachment, vek)
            writtenAttachment = writeAttachment(writer, attachment, progress)
            require(
                cryptoEngine.constantTimeEquals(
                    requireNotNull(authenticatedFingerprint),
                    requireNotNull(writtenAttachment).fingerprint,
                ),
            ) { "The attachment object changed while the backup was created" }
            requireNotNull(writtenAttachment).byteCount
        } finally {
            authenticatedFingerprint?.let(cryptoEngine::secureWipe)
            writtenAttachment?.fingerprint?.let(cryptoEngine::secureWipe)
            BackupMetadataValue.Attachment(attachment).clear()
        }
    }

    private suspend fun readAttachment(
        reader: BackupV2Reader,
        attachmentId: String,
        stagedPath: String?,
        progress: AttachmentProgress,
        beforeStaging: suspend (Long) -> Unit = {},
    ): Long {
        val startRecord = reader.readRecord(BackupRecordType.ATTACHMENT_START)
        val encryptedObjectBytes = try {
            parseAttachmentStart(startRecord.plaintext, attachmentId)
        } finally {
            cryptoEngine.secureWipe(startRecord.plaintext)
        }
        require(encryptedObjectBytes in 1..AttachmentContainerCodec.MAX_ENCRYPTED_OBJECT_BYTES)
        return if (stagedPath == null) {
            consumeAttachmentContent(reader, attachmentId, encryptedObjectBytes, sink = null, progress = progress)
        } else {
            beforeStaging(encryptedObjectBytes)
            blobStore.writeAtomically(stagedPath) { sink ->
                consumeAttachmentContent(reader, attachmentId, encryptedObjectBytes, sink, progress)
            }
        }
    }

    private suspend fun consumeAttachmentContent(
        reader: BackupV2Reader,
        attachmentId: String,
        encryptedObjectBytes: Long,
        sink: BufferedSink?,
        progress: AttachmentProgress,
    ): Long {
        val budget = AttachmentContentRecordBudget(encryptedObjectBytes)
        while (!budget.isComplete) {
            budget.requireRecordAvailable()
            val record = reader.readRecord(BackupRecordType.ATTACHMENT_CONTENT)
            try {
                budget.accept(record.plaintext.size)
                sink?.write(record.plaintext)
                progress.advance(record.plaintext.size, budget.consumedBytes, encryptedObjectBytes)
            } finally {
                cryptoEngine.secureWipe(record.plaintext)
            }
        }
        val endRecord = reader.readRecord(BackupRecordType.ATTACHMENT_END)
        try {
            validateAttachmentEnd(
                bytes = endRecord.plaintext,
                expectedAttachmentId = attachmentId,
                expectedBytes = budget.consumedBytes,
                expectedChunks = budget.consumedRecords,
            )
        } finally {
            cryptoEngine.secureWipe(endRecord.plaintext)
        }
        return budget.consumedBytes
    }

    private suspend fun verifyManagedAttachment(entity: AttachmentRecordEntity, vek: ByteArray): ByteArray {
        val key = cryptoEngine.deriveSubkey(
            masterKey = vek,
            context = "attachment:${entity.keyDerivationContext}",
            size = ATTACHMENT_KEY_BYTES,
        ).getOrThrow()
        try {
            return attachmentCodec.decryptObjectAndFingerprint(
                relativePath = entity.storagePath,
                expectedSizeBytes = entity.sizeBytes,
                key = key,
                binding = AttachmentContentBinding(
                    attachmentId = entity.id,
                    credentialId = entity.credentialId,
                    keyDerivationContext = entity.keyDerivationContext,
                    mimeType = entity.mimeType,
                ),
                sink = DISCARDING_ATTACHMENT_SINK,
            )
        } finally {
            cryptoEngine.secureWipe(key)
        }
    }

    private suspend fun requireRestoreCapacity(remainingObjectBytes: Long) {
        val availableBytes = readAvailableBytes() ?: return
        val requiredBytes = minimumRestoreAvailableBytes(remainingObjectBytes)
        if (availableBytes < requiredBytes) {
            throw BackupInsufficientStorageException(requiredBytes, availableBytes)
        }
    }

    private suspend fun insufficientStorageFailure(cause: Throwable) = BackupInsufficientStorageException(
        requiredBytes = null,
        availableBytes = readAvailableBytes(),
        cause = cause,
    )

    @Suppress("TooGenericExceptionCaught") // Capacity reporting is optional and platform-specific.
    private suspend fun readAvailableBytes(): Long? = try {
        blobStore.availableBytes()?.takeIf { it >= 0L }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    private suspend fun readMagic(source: BackupContentSource): ByteArray {
        val expectedSize = BACKUP_V2_MAGIC.size
        val result = ByteArray(expectedSize)
        var offset = 0
        var completed = false
        try {
            while (offset < expectedSize) {
                val temporary = ByteArray(expectedSize - offset)
                try {
                    val count = source.read(temporary)
                    require(count in 1..temporary.size)
                    temporary.copyInto(result, destinationOffset = offset, endIndex = count)
                    offset += count
                } finally {
                    cryptoEngine.secureWipe(temporary)
                }
            }
            require(result.contentEquals(if (formatVersion == 3) BACKUP_V3_MAGIC else BACKUP_V2_MAGIC))
            completed = true
            return result
        } finally {
            if (!completed) cryptoEngine.secureWipe(result)
        }
    }

    private fun randomObjectPath(): String = "objects/${Uuid.random()}.pva"

    private class AttachmentProgress(private val manifest: BackupStreamManifest, private val observer: (Int) -> Unit) {
        private var processed = 0L
        private var completedObjects = 0
        private var reported = 20

        fun advance(bytes: Int, objectPosition: Long, objectSize: Long) {
            processed += bytes
            val total = manifest.managedAttachmentObjectBytes
            val fraction = if (total == null) {
                // Older manifests only declare each object's size as its stream starts.
                (completedObjects + objectPosition.toDouble() / objectSize) / manifest.managedAttachmentCount
            } else {
                processed.toDouble() / total.coerceAtLeast(1L)
            }
            if (objectPosition == objectSize) completedObjects++
            val percent = 20 + (75 * fraction.coerceAtMost(1.0)).toInt()
            if (percent > reported) {
                reported = percent
                observer(percent)
            }
        }
    }

    private data class FirstPass(
        val validated: ValidatedBackupStream,
        val metadataTranscript: ByteArray,
        val vaultId: String,
    )

    private data class WrittenAttachment(
        val byteCount: Long,
        val fingerprint: ByteArray,
    )

    private companion object {
        const val ATTACHMENT_KEY_BYTES = 32
        const val LARGE_VALUE_PAGE_ROWS = 1
        const val SMALL_PAGE_ROWS = 64
        const val REFERENCE_PAGE_ROWS = 512
        val EMPTY_RECORD = byteArrayOf()
        val DISCARDING_ATTACHMENT_SINK = object : AttachmentContentSink {
            override suspend fun write(buffer: ByteArray, byteCount: Int) = Unit
            override suspend fun commit() = Unit
            override suspend fun abort() = Unit
        }
    }
}

internal fun minimumRestoreAvailableBytes(remainingObjectBytes: Long): Long {
    require(remainingObjectBytes >= 0L)
    require(remainingObjectBytes <= Long.MAX_VALUE - AttachmentContainerCodec.MAX_ENCRYPTED_OBJECT_BYTES)
    // The free-space value already reflects live objects. Preserve one maximum-size object as
    // headroom for allocation granularity and capacity changes during the next atomic write.
    return remainingObjectBytes + AttachmentContainerCodec.MAX_ENCRYPTED_OBJECT_BYTES
}

private fun BackupStreamManifest.toInspection(
    warnings: List<VaultBackupService.BackupWarning> = emptyList(),
    passkeys: PasskeyBackupCounts = PasskeyBackupCounts(),
    vaultId: String? = freshness?.vaultId,
) = VaultBackupService.BackupInspection(
    credentialCount = credentialCount,
    folderCount = folderCount,
    tagCount = tagCount,
    attachmentCount = attachmentCount,
    warnings = warnings,
    passkeys = passkeys,
    vaultId = vaultId,
    backupGeneration = freshness?.generation,
    exportedAtEpochMs = freshness?.exportedAt,
)

private fun BackupStreamManifest.toRestoreInspection(
    attachmentCleanupSucceeded: Boolean,
    passkeys: PasskeyBackupCounts,
    vaultId: String,
) = toInspection(
    passkeys = passkeys,
    vaultId = vaultId,
    warnings = if (attachmentCleanupSucceeded) {
        emptyList()
    } else {
        listOf(VaultBackupService.BackupWarning.OBSOLETE_ATTACHMENT_CLEANUP_FAILED)
    },
)

private fun attachmentStartPayload(attachmentId: String, encryptedObjectBytes: Long): ByteArray =
    Buffer().writeLengthPrefixedUtf8(attachmentId).writeLong(encryptedObjectBytes).readByteArray()

private fun parseAttachmentStart(bytes: ByteArray, expectedAttachmentId: String): Long {
    val source = Buffer().write(bytes)
    require(source.readLengthPrefixedUtf8() == expectedAttachmentId)
    val size = source.readLong()
    require(source.exhausted())
    return size
}

private fun attachmentEndPayload(attachmentId: String, totalBytes: Long, chunkCount: Long): ByteArray =
    Buffer()
        .writeLengthPrefixedUtf8(attachmentId)
        .writeLong(totalBytes)
        .writeLong(chunkCount)
        .readByteArray()

private fun validateAttachmentEnd(
    bytes: ByteArray,
    expectedAttachmentId: String,
    expectedBytes: Long,
    expectedChunks: Long,
) {
    val source = Buffer().write(bytes)
    require(source.readLengthPrefixedUtf8() == expectedAttachmentId)
    require(source.readLong() == expectedBytes)
    require(source.readLong() == expectedChunks)
    require(source.exhausted())
}

private fun finalPayload(
    recordCountBeforeFinal: Long,
    managedAttachmentCount: Int,
    totalObjectBytes: Long,
): ByteArray = Buffer()
    .writeLong(recordCountBeforeFinal)
    .writeInt(managedAttachmentCount)
    .writeLong(totalObjectBytes)
    .readByteArray()

private fun validateFinalPayload(
    bytes: ByteArray,
    expectedRecordIndex: Long,
    managedAttachmentCount: Int,
    totalObjectBytes: Long,
) {
    val source = Buffer().write(bytes)
    require(source.readLong() == expectedRecordIndex)
    require(source.readInt() == managedAttachmentCount)
    require(source.readLong() == totalObjectBytes)
    require(source.exhausted())
}

private fun Buffer.writeLengthPrefixedUtf8(value: String): Buffer {
    val encoded = value.encodeToByteArray(throwOnInvalidSequence = true)
    try {
        require(encoded.size <= 512)
        return writeInt(encoded.size).write(encoded)
    } finally {
        encoded.fill(0)
    }
}

internal fun Buffer.readLengthPrefixedUtf8(): String {
    val size = readInt()
    require(size in 1..512)
    val encoded = readByteArray(size.toLong())
    return try {
        encoded.decodeToString(throwOnInvalidSequence = true)
    } finally {
        encoded.fill(0)
    }
}

private const val BACKUP_INVALID_MESSAGE = "The backup password is incorrect or the backup is corrupt."
private const val BACKUP_RESTORE_FAILED_MESSAGE = "The validated backup could not be restored."
