@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.core.database.attachment

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.PaddedPayload
import com.passvault.core.database.dao.AttachmentDao
import com.passvault.core.database.dao.CredentialDao
import com.passvault.core.database.entity.AttachmentRecordEntity
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.database.repository.repositoryResult
import com.passvault.core.domain.model.AttachmentAvailability
import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.AttachmentMetadata
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.codePointLength
import com.passvault.core.domain.model.takeCodePoints
import com.passvault.core.domain.repository.AttachmentContentSink
import com.passvault.core.domain.repository.AttachmentContentSource
import com.passvault.core.domain.repository.AttachmentCorruptedException
import com.passvault.core.domain.repository.AttachmentCountLimitException
import com.passvault.core.domain.repository.AttachmentLegacyContentUnavailableException
import com.passvault.core.domain.repository.AttachmentPolicy
import com.passvault.core.domain.repository.AttachmentRepository
import com.passvault.core.domain.repository.AttachmentTotalSizeLimitException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

private val transferMutex = Mutex()

private object StableAttachmentOperationKey : CoroutineContext.Key<StableAttachmentOperation>

private object StableAttachmentOperation : AbstractCoroutineContextElement(StableAttachmentOperationKey)

class AttachmentRepositoryImpl(
    private val attachmentDao: AttachmentDao,
    private val credentialDao: CredentialDao,
    private val blobStore: AttachmentBlobStore,
    private val cryptoEngine: CryptoEngine,
    private val sessionManager: VaultSessionManager,
    private val clock: Clock = Clock.System,
) : AttachmentRepository, AttachmentLifecycleManager {
    private val operationMutex = Mutex()
    private val codec = AttachmentContainerCodec(blobStore, cryptoEngine)
    private var recoveryCompleted = false

    override suspend fun <T> withStableAttachments(block: suspend () -> T): T {
        checkNoNestedAttachmentOperation()
        return operationMutex.withLock {
            recoverInterruptedOperations()
            withContext(StableAttachmentOperation) { block() }
        }
    }

    private suspend fun <T> withAttachmentOperation(block: suspend () -> T): T {
        checkNoNestedAttachmentOperation()
        return operationMutex.withLock { block() }
    }

    private suspend fun checkNoNestedAttachmentOperation() {
        if (currentCoroutineContext()[StableAttachmentOperationKey] != null) {
            throw IllegalStateException("Attachment repository operations cannot run inside withStableAttachments")
        }
    }

    override suspend fun import(
        credentialId: CredentialId,
        source: AttachmentContentSource,
    ): Result<AttachmentMetadata> {
        return try {
            withAttachmentOperation {
                repositoryResult {
                    recoverInterruptedOperations()
                    sessionManager.withUnlockedSession { vek ->
                        importUnlocked(credentialId, source, vek)
                    }
                }
            }
        } finally {
            // The repository owns the picker handle for the complete import.
            // Closing in one outer finally avoids split ownership and a
            // second close when a platform close operation throws.
            withContext(NonCancellable) { runCatching { source.close() } }
        }
    }

    private suspend fun importUnlocked(
        credentialId: CredentialId,
        source: AttachmentContentSource,
        vek: ByteArray,
    ): AttachmentMetadata {
        require(credentialDao.exists(credentialId.value)) { "The credential does not exist" }
        val managedBytes = validateImportBounds(credentialId, source.declaredSizeBytes)
        val existingNames = attachmentDao.getByCredential(credentialId.value).map { entity ->
            readAttachmentFilename(entity, credentialId.value, vek, cryptoEngine)
        }
        val fileName = uniqueFileName(AttachmentPolicy.validateFileName(source.displayName), existingNames)
        val attachmentId = Uuid.random().toString()
        val keyContext = Uuid.random().toString()
        val storagePath = "objects/${Uuid.random()}.pva"
        val key = deriveAttachmentKey(vek, keyContext)
        var encryptedFilename: com.passvault.core.crypto.EncryptedData? = null
        var completed = false
        try {
            val filename = encryptFilename(fileName, attachmentId, credentialId.value, key)
            encryptedFilename = filename
            val staging = newStagingEntity(
                attachmentId = attachmentId,
                credentialId = credentialId.value,
                keyContext = keyContext,
                storagePath = storagePath,
                encryptedFilename = filename,
                declaredSize = source.declaredSizeBytes,
            )
            val stored = codec.encryptToObject(
                relativePath = storagePath,
                source = source,
                key = key,
                bindingWithoutMime = staging.toBinding(),
                existingCredentialBytes = managedBytes,
            )
            val ready = staging.copy(
                mimeType = stored.mimeType,
                sizeBytes = stored.sizeBytes,
                storageState = AttachmentRecordEntity.STORAGE_STATE_READY,
            )
            // Publish the row only after the object has been atomically
            // completed. A crash before this insert leaves an unreferenced
            // object for conservative recovery, never a live partial row.
            attachmentDao.insert(ready)
            completed = true
            return ready.toMetadata(fileName)
        } finally {
            try {
                encryptedFilename?.clear()
                cryptoEngine.secureWipe(key)
            } finally {
                // Filesystem/Room compensation may suspend. Do not retain the
                // derived key while waiting to establish deletion authority.
                if (!completed) cleanupFailedImport(storagePath)
            }
        }
    }

    /** Caller owns both vault sessions and attachment operation locks, and the destination Room transaction. */
    internal suspend fun copyUnlocked(
        entity: AttachmentRecordEntity,
        sourceKey: ByteArray,
        target: AttachmentRepositoryImpl,
        targetId: CredentialId,
        targetKey: ByteArray,
    ): AttachmentMetadata {
        val filename = readAttachmentFilename(entity, entity.credentialId, sourceKey, cryptoEngine)
        require(filename is AttachmentFilenameRead.Readable)
        if (entity.requireStableStorageKind() == AttachmentStorageKind.LEGACY) {
            return target.copyLegacyMetadata(entity, filename, targetId, targetKey)
        }
        require(!filename.requiresRename) { "Managed attachment needs a filename repair before duplication" }
        val key = deriveAttachmentKey(sourceKey, entity.keyDerivationContext)
        return try {
            requireManagedEntity(entity)
            transferAttachment(
                filename.value, entity.sizeBytes,
                decrypt = { sink ->
                    codec.decryptObject(entity.storagePath, entity.sizeBytes, key, entity.toBinding(), sink)
                },
                import = { source -> target.importUnlocked(targetId, source, targetKey) },
            )
        } finally {
            cryptoEngine.secureWipe(key)
            // A rollback after object publication leaves an unreferenced encrypted object for the next recovery sweep.
            target.recoveryCompleted = false
        }
    }

    /** Called with the attachment lock and the vault writer transaction held. */
    internal suspend fun rotateObject(
        entity: AttachmentRecordEntity,
        oldVek: ByteArray,
        newVek: ByteArray,
    ) {
        val filename = readAttachmentFilename(entity, entity.credentialId, oldVek, cryptoEngine)
        require(filename is AttachmentFilenameRead.Readable)
        val newKey = deriveAttachmentKey(newVek, entity.keyDerivationContext)
        try {
            val encrypted = encryptFilename(filename.value, entity.id, entity.credentialId, newKey)
            try {
                val path = when (entity.requireStableStorageKind()) {
                    AttachmentStorageKind.LEGACY -> entity.storagePath
                    AttachmentStorageKind.MANAGED -> rotateManagedObject(entity, filename.value, oldVek, newKey)
                }
                attachmentDao.update(entity.copy(
                    encryptedFilename = CryptoEnvelope.encode(encrypted),
                    filenameNonce = encrypted.nonce.copyOf(),
                    storagePath = path,
                ))
            } finally {
                encrypted.clear()
            }
        } finally {
            newKey.fill(0)
        }
    }

    private suspend fun rotateManagedObject(
        entity: AttachmentRecordEntity,
        filename: String,
        oldVek: ByteArray,
        newKey: ByteArray,
    ): String {
        val newPath = "objects/${Uuid.random()}.pva"
        val oldKey = deriveAttachmentKey(oldVek, entity.keyDerivationContext)
        val binding = entity.toBinding()
        recoveryCompleted = false
        try {
            val stored = transferAttachment(
                filename, entity.sizeBytes,
                decrypt = { sink -> codec.decryptObject(entity.storagePath, entity.sizeBytes, oldKey, binding, sink) },
                import = { source -> codec.encryptToObject(newPath, source, newKey, binding, 0) },
            )
            check(stored.sizeBytes == entity.sizeBytes && stored.mimeType == entity.mimeType)
            codec.decryptObject(newPath, entity.sizeBytes, newKey, binding, DISCARDING_SINK)
            return newPath
        } finally {
            oldKey.fill(0)
        }
    }

    internal suspend fun reclaimRotationObjects() = recoverInterruptedOperations()

    private suspend fun copyLegacyMetadata(
        original: AttachmentRecordEntity, filename: AttachmentFilenameRead.Readable,
        target: CredentialId, vek: ByteArray,
    ): AttachmentMetadata {
        requireAttachmentSlot(attachmentDao.getOccupiedSlotCount(target.value))
        val id = Uuid.random().toString()
        val context = Uuid.random().toString()
        val key = deriveAttachmentKey(vek, context)
        try {
            val encrypted = encryptFilename(filename.value, id, target.value, key)
            try {
                val copy = original.copy(
                    id = id, credentialId = target.value, encryptedFilename = CryptoEnvelope.encode(encrypted),
                    filenameNonce = encrypted.nonce.copyOf(), keyDerivationContext = context,
                    storagePath = "legacy/$id", createdAt = clock.now().toEpochMilliseconds(),
                )
                attachmentDao.insert(copy)
                return copy.toMetadata(filename.value).copy(availability = AttachmentAvailability.LEGACY_METADATA_ONLY)
            } finally {
                encrypted.clear()
            }
        } finally {
            key.fill(0)
        }
    }

    internal suspend fun <T> withCopyLocks(target: AttachmentRepositoryImpl, block: suspend () -> T): T =
        transferMutex.withLock {
            withStableAttachments {
                if (target === this) block() else target.operationMutex.withLock {
                    target.recoverInterruptedOperations()
                    block()
                }
            }
        }

    private suspend fun validateImportBounds(
        credentialId: CredentialId,
        declaredSize: Long?,
    ): Long {
        declaredSize?.let(AttachmentPolicy::validateFileSize)
        requireAttachmentSlot(attachmentDao.getOccupiedSlotCount(credentialId.value))
        val managedBytes = attachmentDao.getManagedSizeBytes(credentialId.value)
        require(managedBytes in 0..AttachmentPolicy.MAX_TOTAL_SIZE_PER_CREDENTIAL_BYTES)
        declaredSize?.let { requireAggregateCapacity(managedBytes, it) }
        return managedBytes
    }

    private fun requireAttachmentSlot(occupiedSlotCount: Int) {
        if (occupiedSlotCount >= AttachmentPolicy.MAX_ATTACHMENTS_PER_CREDENTIAL) {
            throw AttachmentCountLimitException()
        }
    }

    private fun requireAggregateCapacity(existingBytes: Long, incomingBytes: Long) {
        if (existingBytes + incomingBytes > AttachmentPolicy.MAX_TOTAL_SIZE_PER_CREDENTIAL_BYTES) {
            throw AttachmentTotalSizeLimitException()
        }
    }

    private fun newStagingEntity(
        attachmentId: String,
        credentialId: String,
        keyContext: String,
        storagePath: String,
        encryptedFilename: com.passvault.core.crypto.EncryptedData,
        declaredSize: Long?,
    ) = AttachmentRecordEntity(
        id = attachmentId,
        credentialId = credentialId,
        encryptedFilename = CryptoEnvelope.encode(encryptedFilename),
        filenameNonce = encryptedFilename.nonce.copyOf(),
        mimeType = DEFAULT_MIME_TYPE,
        sizeBytes = declaredSize ?: 0,
        storagePath = storagePath,
        keyDerivationContext = keyContext,
        createdAt = clock.now().toEpochMilliseconds(),
        contentFormatVersion = AttachmentPolicy.CONTENT_FORMAT_VERSION,
        storageState = AttachmentRecordEntity.STORAGE_STATE_STAGING,
    )

    override suspend fun rename(
        credentialId: CredentialId,
        attachmentId: AttachmentId,
        newFileName: String,
    ): Result<AttachmentMetadata> = withAttachmentOperation {
        repositoryResult {
            recoverInterruptedOperations()
            sessionManager.withUnlockedSession { vek ->
                val entity = requireAttachment(credentialId, attachmentId)
                entity.requireStableStorageKind()
                val existingNames = attachmentDao.getByCredential(credentialId.value)
                    .filterNot { it.id == attachmentId.value }
                    .map { sibling -> readAttachmentFilename(sibling, credentialId.value, vek, cryptoEngine) }
                val fileName = uniqueFileName(AttachmentPolicy.validateFileName(newFileName), existingNames)
                val key = deriveAttachmentKey(vek, entity.keyDerivationContext)
                var encrypted: com.passvault.core.crypto.EncryptedData? = null
                try {
                    val filename = encryptFilename(fileName, entity.id, entity.credentialId, key)
                    encrypted = filename
                    attachmentDao.update(
                        entity.copy(
                            encryptedFilename = CryptoEnvelope.encode(filename),
                            filenameNonce = filename.nonce.copyOf(),
                        ),
                    )
                    entity.toMetadata(fileName)
                } finally {
                    encrypted?.clear()
                    cryptoEngine.secureWipe(key)
                }
            }
        }
    }

    override suspend fun delete(
        credentialId: CredentialId,
        attachmentId: AttachmentId,
    ): Result<Unit> = withAttachmentOperation {
        repositoryResult {
            recoverInterruptedOperations()
            sessionManager.withUnlockedSession {
                val entity = requireAttachment(credentialId, attachmentId)
                val storageKind = entity.requireStableStorageKind()
                // The Room delete is the commit point. If it fails, the row still
                // references an intact object. Only a validated managed row grants
                // authority to delete a filesystem object.
                attachmentDao.deleteById(entity.id)
                if (storageKind == AttachmentStorageKind.MANAGED) {
                    recoveryCompleted = false
                    withContext(NonCancellable) { runCatching { blobStore.delete(entity.storagePath) } }
                }
            }
            Unit
        }
    }

    override suspend fun copyContentTo(
        credentialId: CredentialId,
        attachmentId: AttachmentId,
        sink: AttachmentContentSink,
    ): Result<Unit> = withAttachmentOperation {
        var committed = false
        try {
            repositoryResult {
                recoverInterruptedOperations()
                sessionManager.withUnlockedSession { vek ->
                    val entity = requireManagedEntity(requireAttachment(credentialId, attachmentId))
                    val key = deriveAttachmentKey(vek, entity.keyDerivationContext)
                    try {
                        codec.decryptObject(
                            relativePath = entity.storagePath,
                            expectedSizeBytes = entity.sizeBytes,
                            key = key,
                            binding = entity.toBinding(),
                            sink = sink,
                        )
                        sink.commit()
                        committed = true
                    } finally {
                        cryptoEngine.secureWipe(key)
                    }
                }
            }
        } finally {
            if (!committed) withContext(NonCancellable) { runCatching { sink.abort() } }
        }
    }

    override suspend fun verify(
        credentialId: CredentialId,
        attachmentId: AttachmentId,
    ): Result<Unit> = withAttachmentOperation {
        repositoryResult {
            recoverInterruptedOperations()
            sessionManager.withUnlockedSession { vek ->
                val entity = requireManagedEntity(requireAttachment(credentialId, attachmentId))
                val key = deriveAttachmentKey(vek, entity.keyDerivationContext)
                try {
                    codec.decryptObject(
                        relativePath = entity.storagePath,
                        expectedSizeBytes = entity.sizeBytes,
                        key = key,
                        binding = entity.toBinding(),
                        sink = DISCARDING_SINK,
                    )
                } finally {
                    cryptoEngine.secureWipe(key)
                }
            }
        }
    }

    override suspend fun deleteCredentialAndAttachments(
        credentialId: String,
        session: VaultSessionManager,
        deleteCredential: suspend () -> Unit,
    ) = withAttachmentOperation {
        session.withUnlockedSession {
            if (credentialDao.exists(credentialId)) {
                recoverInterruptedOperations()
                deleteUnlocked(credentialId, deleteCredential)
            }
        }
    }

    private suspend fun deleteUnlocked(credentialId: String, deleteCredential: suspend () -> Unit) {
        val attachments = attachmentDao.getByCredential(credentialId)
        val managedPaths = attachments.mapNotNull { entity ->
            when (entity.requireStableStorageKind()) {
                AttachmentStorageKind.LEGACY -> null
                AttachmentStorageKind.MANAGED -> entity.storagePath
            }
        }

        // Credential deletion (including Room's attachment-row cascade) is
        // the commit point. Objects are deleted only afterwards, so a failed
        // database operation cannot leave live attachment rows without data.
        deleteCredential()
        recoveryCompleted = false
        withContext(NonCancellable) {
            managedPaths.forEach { path -> runCatching { blobStore.delete(path) } }
        }
    }

    /**
     * Reclaims only rows that cannot own a published object. A persisted state
     * marker is not sufficient authority to delete an object: contradictory
     * rows are quarantined by failing closed, and every current-format path is
     * protected from the orphan sweep regardless of its mutable state value.
     */
    private suspend fun recoverInterruptedOperations() {
        if (recoveryCompleted) return
        var quarantinedRowFound = false
        attachmentDao.getPendingOperations().forEach { entity ->
            if (!entity.referencesManagedObject() || blobStore.exists(entity.storagePath)) {
                quarantinedRowFound = true
            } else {
                // Atomic object publication guarantees that a missing final
                // path has no usable content. Removing this incomplete row is
                // safe; any temporary file is reclaimed by the sweep below.
                attachmentDao.deleteById(entity.id)
            }
        }
        blobStore.removeUnreferencedObjects(attachmentDao.getManagedStoragePaths().toSet())
        if (quarantinedRowFound) throw AttachmentCorruptedException()
        recoveryCompleted = true
    }

    private suspend fun cleanupFailedImport(
        storagePath: String,
    ) = withContext(NonCancellable) {
        recoveryCompleted = false
        // Room may commit an insert before cancellation wins its result delivery.
        // Failed delivery is not failed persistence. Only proven absence of any
        // durable reference grants deletion authority; query failure retains the
        // object for a later conservative recovery sweep.
        val referenced = runCatching { attachmentDao.hasStoragePathReference(storagePath) }.getOrNull()
        if (referenced == false) runCatching { blobStore.delete(storagePath) }
    }

    private suspend fun requireAttachment(
        credentialId: CredentialId,
        attachmentId: AttachmentId,
    ): AttachmentRecordEntity = requireNotNull(
        attachmentDao.getById(attachmentId.value, credentialId.value),
    ) { "The attachment does not exist" }

    private fun requireManagedEntity(entity: AttachmentRecordEntity): AttachmentRecordEntity {
        if (entity.requireStableStorageKind() != AttachmentStorageKind.MANAGED) {
            throw AttachmentLegacyContentUnavailableException()
        }
        require(entity.sizeBytes in 0..AttachmentPolicy.MAX_FILE_SIZE_BYTES)
        return entity
    }

    private suspend fun deriveAttachmentKey(vek: ByteArray, context: String): ByteArray =
        cryptoEngine.deriveSubkey(vek, "attachment:$context", KEY_BYTES).getOrThrow()

    private suspend fun encryptFilename(
        fileName: String,
        attachmentId: String,
        credentialId: String,
        key: ByteArray,
    ): com.passvault.core.crypto.EncryptedData {
        val plaintext = fileName.encodeToByteArray(throwOnInvalidSequence = true)
        val associatedData = attachmentFilenameAssociatedData(attachmentId, credentialId)
        return try {
            PaddedPayload.encrypt(
                cryptoEngine = cryptoEngine,
                plaintext = plaintext,
                key = key,
                associatedData = associatedData,
                maxPlaintextBytes = MAX_FILENAME_UTF8_BYTES,
            ).getOrThrow()
        } finally {
            cryptoEngine.secureWipe(plaintext)
            cryptoEngine.secureWipe(associatedData)
        }
    }

    private fun uniqueFileName(requested: String, existing: List<AttachmentFilenameRead>): String {
        val normalized = existing.mapTo(mutableSetOf()) { filename ->
            AttachmentPolicy.canonicalFileNameKey(filename.collisionName)
        }
        if (AttachmentPolicy.canonicalFileNameKey(requested) !in normalized) return requested
        val dot = requested.lastIndexOf('.').takeIf { it in 1 until requested.lastIndex }
        val stem = if (dot == null) requested else requested.substring(0, dot)
        val extension = if (dot == null) "" else requested.substring(dot)
        for (number in 2..AttachmentPolicy.MAX_ATTACHMENTS_PER_CREDENTIAL + 1) {
            val suffix = " ($number)"
            val allowedStemCodePoints = AttachmentPolicy.MAX_FILE_NAME_CODE_POINTS -
                extension.codePointLength() - suffix.codePointLength()
            require(allowedStemCodePoints > 0)
            val candidate = stem.takeCodePoints(allowedStemCodePoints) + suffix + extension
            if (AttachmentPolicy.canonicalFileNameKey(candidate) !in normalized) return candidate
        }
        error("A unique attachment filename could not be allocated")
    }

    private fun AttachmentRecordEntity.toBinding() = AttachmentContentBinding(
        attachmentId = id,
        credentialId = credentialId,
        keyDerivationContext = keyDerivationContext,
        mimeType = mimeType,
    )

    private fun AttachmentRecordEntity.toMetadata(fileName: String) = AttachmentMetadata(
        id = AttachmentId(id),
        fileName = fileName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        createdAt = Instant.fromEpochMilliseconds(createdAt),
        availability = when (requireStableStorageKind()) {
            AttachmentStorageKind.MANAGED -> AttachmentAvailability.AVAILABLE
            AttachmentStorageKind.LEGACY -> AttachmentAvailability.LEGACY_METADATA_ONLY
        },
    )

    private companion object {
        const val KEY_BYTES = 32
        const val MAX_FILENAME_UTF8_BYTES = AttachmentPolicy.MAX_FILE_NAME_CODE_POINTS * 4
        const val DEFAULT_MIME_TYPE = "application/octet-stream"
        val DISCARDING_SINK = object : AttachmentContentSink {
            override suspend fun write(buffer: ByteArray, byteCount: Int) = Unit
            override suspend fun commit() = Unit
            override suspend fun abort() = Unit
        }
    }
}
