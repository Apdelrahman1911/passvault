package com.passvault.core.database.repository

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import com.passvault.core.crypto.CiphertextAuthenticationException
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.DerivedKey
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.crypto.Argon2Parameters
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.crypto.WrappedKey
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.attachment.AttachmentRepositoryImpl
import com.passvault.core.database.backup.BackupGenerationAnchor
import com.passvault.core.database.dao.PasswordAttemptState
import com.passvault.core.database.dao.VaultMetadataDao
import com.passvault.core.database.entity.VaultMetadataEntity
import com.passvault.core.database.item.SyncCheckpointTable
import com.passvault.core.database.mcp.McpTokenSlotTable
import com.passvault.core.domain.model.MasterPasswordPolicy
import com.passvault.core.domain.model.SessionId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.VaultId
import com.passvault.core.domain.model.VaultMetadata
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.LockReason
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.security.BiometricPromptController
import com.passvault.core.security.NoOpBiometricPromptController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.passvault.core.domain.repository.VaultKdfConfiguration
import com.passvault.core.domain.repository.VaultKdfSettings
import kotlin.time.Instant
import kotlin.time.Clock
import okio.Buffer

/**
 * Owns vault metadata and the in-memory VEK session.
 *
 * The repository is deliberately the only runtime owner of the VEK.  All
 * transitions are serialized so a lock cannot race an unlock. Repository
 * operations receive tracked, revocable key leases so lock can cancel an
 * operation without waiting indefinitely for arbitrary suspending work.
 */
// VEK transitions and revocable-lease cleanup deliberately share one serialized state owner.
@Suppress("TooManyFunctions", "LargeClass")
class VaultRepositoryImpl(
    private val vaultMetadataDao: VaultMetadataDao,
    private val cryptoEngine: CryptoEngine,
    private val keyHierarchy: VaultKeyHierarchy,
    private val biometricPromptController: BiometricPromptController = NoOpBiometricPromptController,
) : VaultRepository, VaultSessionManager, VaultKdfConfiguration {

    private val transitionMutex = Mutex()
    private val sessionMutex = Mutex()
    private val operationMutex = Mutex()
    private val lockIntents = LockIntentTracker()
    private val _sessionState = MutableStateFlow<VaultSessionState>(VaultSessionState.Uninitialized)

    private var credentialSessionData: CredentialSessionData? = null
    private var currentVek: ByteArray? = null
    private var nextLeaseId = 0L
    private val activeLeases = mutableMapOf<Long, SessionLease>()
    private var cachedAttemptState: PasswordAttemptState? = null
    private var attemptStateLoaded = false

    companion object {
        private const val MIN_VAULT_FORMAT_VERSION = 1
        private const val MAX_VAULT_FORMAT_VERSION = 2
        private const val INITIAL_VAULT_FORMAT_VERSION = 1
        private const val CRYPTO_FORMAT_VERSION = 2
        private const val ARGON2_ALGORITHM_ID = "Argon2id"
        private const val VERIFICATION_AAD = "verification"
        private const val GENERATION_MAGIC = 0x505656454b47454eL
        private const val ARGON2_SALT_BYTES = 16
        private const val VERIFICATION_BYTES = 32
        private const val VEK_BYTES = 32
        private const val NONCE_BYTES = 24
        private const val AEAD_MAGIC_BYTES = 4
        private const val AEAD_TAG_BYTES = 16
        private const val FIXED_SECRET_ENVELOPE_BYTES = AEAD_MAGIC_BYTES + VEK_BYTES + AEAD_TAG_BYTES
        private const val MAX_FIXED_SECRET_ENVELOPE_BYTES = FIXED_SECRET_ENVELOPE_BYTES + AEAD_TAG_BYTES
        private const val MIN_ARGON2_OPS = 2
        private const val MAX_ARGON2_OPS = 10
        private const val MIN_ARGON2_MEM = 32 * 1024 * 1024
        private const val MAX_ARGON2_MEM = 256 * 1024 * 1024
        // The current libsodium binding does not expose an Argon2 parallelism
        // argument. Persisting any value other than one would claim to use a
        // KDF parameter that is silently ignored during unlock.
        private const val SUPPORTED_ARGON2_PARALLELISM = 1
        private const val MAX_FAILED_ATTEMPTS = 100
        private const val MAX_PASSWORD_DELAY_MS = 5_000L
        private const val LEASE_CANCELLATION_TIMEOUT_MILLIS = 2_000L
    }

    private class SessionLease(
        val id: Long,
        val key: ByteArray,
        val operation: Job,
        val credentialData: CredentialSessionData,
    ) {
        val released = CompletableDeferred<Unit>()
        var revoked = false
        var wipeFailure: Throwable? = null
    }

    override fun getSessionState(): Flow<VaultSessionState> = _sessionState.asStateFlow()

    override suspend fun matchesMasterPassword(candidate: SensitiveText): Boolean {
        if (!MasterPasswordPolicy.acceptsExisting(candidate)) return false
        return withUnlockedSession { activeVek ->
            val metadata = vaultMetadataDao.get()
                ?: throw IllegalStateException("Vault does not exist")
            validateMetadataForUnlock(metadata)

            authenticateCurrentPassword(metadata, candidate, activeVek)
        }
    }

    private suspend fun authenticateCurrentPassword(
        metadata: VaultMetadataEntity,
        password: SensitiveText,
        activeVek: ByteArray,
    ): Boolean {
        awaitPasswordAttempt()
        val candidateVek = try {
            unwrapVaultKey(metadata, password)
        } catch (_: CiphertextAuthenticationException) {
            recordFailedPasswordAttempt()
            return false
        }
        return try {
            val matched = cryptoEngine.constantTimeEquals(candidateVek, activeVek)
            if (matched) clearPasswordAttemptState() else recordFailedPasswordAttempt()
            matched
        } finally {
            cryptoEngine.secureWipe(candidateVek)
        }
    }

    suspend fun passwordRetryState(): PasswordAttemptState? = loadPasswordAttemptState()

    private suspend fun loadPasswordAttemptState(): PasswordAttemptState? {
        if (!attemptStateLoaded) {
            cachedAttemptState = vaultMetadataDao.passwordAttemptState()
            attemptStateLoaded = true
        }
        return cachedAttemptState
    }

    private suspend fun clearPasswordAttemptState() {
        cachedAttemptState = null
        attemptStateLoaded = true
        vaultMetadataDao.clearPasswordAttemptState()
    }

    private suspend fun awaitPasswordAttempt() {
        val next = loadPasswordAttemptState()?.nextAllowedAttemptEpochMs ?: return
        val now = Clock.System.now().toEpochMilliseconds().coerceAtLeast(0L)
        delay((next.coerceAtLeast(0L) - now).coerceIn(0L, MAX_PASSWORD_DELAY_MS))
    }

    private suspend fun recordFailedPasswordAttempt() = withContext(NonCancellable) {
        val previous = loadPasswordAttemptState()?.failures?.coerceIn(0, MAX_FAILED_ATTEMPTS) ?: 0
        val attempts = (previous + 1).coerceAtMost(MAX_FAILED_ATTEMPTS)
        val delayMs = ((attempts - 2) * 500L).coerceIn(0L, MAX_PASSWORD_DELAY_MS)
        val nextAllowed = Clock.System.now().toEpochMilliseconds() + delayMs
        cachedAttemptState = PasswordAttemptState(attempts, nextAllowed)
        attemptStateLoaded = true
        vaultMetadataDao.writePasswordAttemptState(attempts, nextAllowed)
    }

    override suspend fun exists(): Result<Boolean> = operationResult {
        vaultMetadataDao.exists()
    }

    override suspend fun create(masterPassword: SensitiveText): Result<VaultId> =
        withExclusiveSessionTransition {
            if (!MasterPasswordPolicy.accepts(masterPassword)) {
                return@withExclusiveSessionTransition Result.failure(
                    IllegalArgumentException("Master password does not meet policy"),
                )
            }
            if (vaultMetadataDao.exists()) {
                return@withExclusiveSessionTransition Result.failure(IllegalStateException("Vault already exists"))
            }

            var metadata: VaultMetadataEntity? = null
            try {
                metadata = prepareInitialMetadata(masterPassword)
                vaultMetadataDao.insert(metadata)
                _sessionState.value = VaultSessionState.Locked()
                Result.success(VaultId(metadata.vaultId))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                Result.failure(IllegalStateException("Unable to create vault"))
            } finally {
                metadata?.clearCryptoMaterial()
            }
        }

    private suspend fun prepareInitialMetadata(masterPassword: SensitiveText): VaultMetadataEntity {
        var vek: ByteArray? = null
        var salt: ByteArray? = null
        var passwordBytes: ByteArray? = null
        var derivedKey: DerivedKey? = null
        var verificationData: ByteArray? = null
        var wrappedVek: WrappedKey? = null
        var encryptedVerification: EncryptedData? = null
        return try {
            vek = keyHierarchy.generateVEK().getOrThrow()
            val params = cryptoEngine.benchmarkArgon2().safeForVault()
            salt = cryptoEngine.generateRandom(ARGON2_SALT_BYTES).getOrThrow()
            passwordBytes = masterPassword.toUtf8ByteArray()
            derivedKey = cryptoEngine.deriveKey(
                password = passwordBytes,
                salt = salt,
                opsLimit = params.opsLimit,
                memLimit = params.memLimit,
            ).getOrThrow()
            wrappedVek = keyHierarchy.wrapVEK(vek, derivedKey.key).getOrThrow()
            verificationData = cryptoEngine.generateRandom(VERIFICATION_BYTES).getOrThrow()
            encryptedVerification = cryptoEngine.encrypt(
                plaintext = verificationData,
                key = vek,
                associatedData = VERIFICATION_AAD.encodeToByteArray(),
            ).getOrThrow()
            initialMetadata(params, salt, wrappedVek, encryptedVerification)
        } finally {
            verificationData?.let { cryptoEngine.secureWipe(it) }
            passwordBytes?.let { cryptoEngine.secureWipe(it) }
            derivedKey?.clear()
            salt?.let { cryptoEngine.secureWipe(it) }
            wrappedVek?.clear()
            encryptedVerification?.clear()
            vek?.let { cryptoEngine.secureWipe(it) }
        }
    }

    private fun initialMetadata(
        params: Argon2Parameters,
        salt: ByteArray,
        wrappedVek: WrappedKey,
        encryptedVerification: EncryptedData,
    ): VaultMetadataEntity = VaultMetadataEntity(
        id = 1,
        vaultFormatVersion = INITIAL_VAULT_FORMAT_VERSION,
        cryptoFormatVersion = CRYPTO_FORMAT_VERSION,
        vaultId = "vault-${kotlin.uuid.Uuid.random()}",
        argon2AlgorithmId = ARGON2_ALGORITHM_ID,
        argon2Salt = salt.copyOf(),
        argon2OpsLimit = params.opsLimit,
        argon2MemLimit = params.memLimit,
        argon2Parallelism = SUPPORTED_ARGON2_PARALLELISM,
        wrappedVek = wrappedVek.ciphertext.copyOf(),
        vekNonce = wrappedVek.nonce.copyOf(),
        encryptedVerificationRecord = CryptoEnvelope.encode(encryptedVerification),
        verificationNonce = encryptedVerification.nonce.copyOf(),
        createdAt = Clock.System.now().toEpochMilliseconds(),
        lastAccessedAt = null,
        entryCount = 0,
    )

    override suspend fun unlock(masterPassword: SensitiveText): Result<SessionId> =
        withExclusiveSessionTransition {
            if (!MasterPasswordPolicy.acceptsExisting(masterPassword)) {
                return@withExclusiveSessionTransition Result.failure(
                    IllegalArgumentException("Master password length is invalid"),
                )
            }
            if (_sessionState.value is VaultSessionState.Locking) {
                return@withExclusiveSessionTransition Result.failure(
                    IllegalStateException("Vault lock is in progress"),
                )
            }
            if (_sessionState.value is VaultSessionState.Unlocked && currentVek != null) {
                return@withExclusiveSessionTransition Result.failure(IllegalStateException("Vault already unlocked"))
            }
            val unlockGeneration = try {
                lockIntents.snapshotGeneration()
            } catch (preempted: UnlockPreemptedException) {
                _sessionState.value = VaultSessionState.Locked(preempted.reason)
                return@withExclusiveSessionTransition preemptedUnlockResult()
            }

            currentVek?.let { cryptoEngine.secureWipe(it) }
            credentialSessionData = null
            currentVek = null

            var candidateVek: ByteArray? = null
            try {
                awaitPasswordAttempt()
                _sessionState.value = VaultSessionState.Unlocking
                val metadata = vaultMetadataDao.get()
                    ?: throw IllegalStateException("Vault does not exist")
                // Persisted KDF parameters are untrusted; reject malformed metadata before allocating KDF resources.
                validateMetadataForUnlock(metadata)
                candidateVek = unwrapVaultKey(metadata, masterPassword)
                verifyVaultKey(metadata, candidateVek)
                clearPasswordAttemptState()
                Result.success(openSession(candidateVek, unlockGeneration))
            } catch (cancel: CancellationException) {
                _sessionState.value = VaultSessionState.Locked()
                throw cancel
            } catch (preempted: UnlockPreemptedException) {
                _sessionState.value = VaultSessionState.Locked(preempted.reason)
                preemptedUnlockResult()
            } catch (_: CiphertextAuthenticationException) {
                _sessionState.value = VaultSessionState.Locked()
                runCatching { recordFailedPasswordAttempt() }
                Result.failure(IllegalStateException("Unable to unlock vault"))
            } catch (_: Exception) {
                _sessionState.value = VaultSessionState.Locked()
                Result.failure(IllegalStateException("Unable to unlock vault"))
            } finally {
                candidateVek?.let { cryptoEngine.secureWipe(it) }
            }
        }

    /** Captures admission before the caller starts metadata lookup or OS authentication. */
    internal suspend fun beginBiometricUnlock(): Result<BiometricUnlockAttempt> =
        try {
            currentCoroutineContext().ensureActive()
            Result.success(BiometricUnlockAttempt(this, lockIntents.snapshotGeneration()))
        } catch (_: UnlockPreemptedException) {
            Result.failure(VaultSessionLockedException())
        }

    /**
     * Opens a session with a key released by an OS biometric policy, using the
     * admission captured before that attempt began. The key is authenticated
     * against the vault verification record before becoming the session key.
     */
    internal suspend fun unlockWithBiometricKey(
        vaultKey: ByteArray,
        attempt: BiometricUnlockAttempt,
    ): Result<SessionId> =
        withExclusiveSessionTransition {
            currentCoroutineContext().ensureActive()
            if (!isCurrentBiometricAttempt(attempt)) {
                // A foreign or stale caller owns no session here. Do not relock
                // or wipe a newer valid session or classify its key as invalidated.
                return@withExclusiveSessionTransition Result.failure(VaultSessionLockedException())
            }
            val unlockGeneration = attempt.lockGeneration
            if (vaultKey.size != VEK_BYTES) {
                return@withExclusiveSessionTransition Result.failure(BiometricVaultKeyRejectedException())
            }
            if (_sessionState.value is VaultSessionState.Locking) {
                return@withExclusiveSessionTransition Result.failure(
                    IllegalStateException("Vault lock is in progress"),
                )
            }
            val activeSession = _sessionState.value as? VaultSessionState.Unlocked
            if (activeSession != null && currentVek != null) {
                // Treat an already-open session as success. This avoids a race
                // where a concurrent password unlock succeeds and the caller
                // mistakes the still-valid biometric key for an invalid one.
                return@withExclusiveSessionTransition try {
                    Result.success(lockIntents.commit(unlockGeneration) { activeSession.sessionId })
                } catch (_: UnlockPreemptedException) {
                    Result.failure(VaultSessionLockedException())
                }
            }

            currentVek?.let { cryptoEngine.secureWipe(it) }
            credentialSessionData = null
            currentVek = null
            _sessionState.value = VaultSessionState.Unlocking
            var candidateVek: ByteArray? = null
            try {
                val metadata = vaultMetadataDao.get()
                    ?: throw IllegalStateException("Vault does not exist")
                validateMetadataForUnlock(metadata)
                candidateVek = vaultKey.copyOf()
                verifyBiometricVaultKey(metadata, candidateVek)
                clearPasswordAttemptState()
                Result.success(openSession(candidateVek, unlockGeneration))
            } catch (cancel: CancellationException) {
                _sessionState.value = VaultSessionState.Locked()
                throw cancel
            } catch (preempted: UnlockPreemptedException) {
                _sessionState.value = VaultSessionState.Locked(preempted.reason)
                preemptedUnlockResult()
            } catch (rejected: BiometricVaultKeyRejectedException) {
                _sessionState.value = VaultSessionState.Locked()
                Result.failure(rejected)
            } catch (_: Exception) {
                _sessionState.value = VaultSessionState.Locked()
                Result.failure(IllegalStateException("Unable to unlock vault"))
            } finally {
                candidateVek?.let { cryptoEngine.secureWipe(it) }
            }
        }

    private suspend fun isCurrentBiometricAttempt(attempt: BiometricUnlockAttempt): Boolean {
        if (attempt.repositoryIdentity !== this) return false
        return try {
            lockIntents.verify(attempt.lockGeneration)
            true
        } catch (_: UnlockPreemptedException) {
            false
        }
    }

    override suspend fun lock(reason: LockReason): Result<Unit> {
        cancelBiometricPromptBeforeLock()
        // Once the transition starts, caller cancellation must not leave the
        // repository-owned key or a tracked lease live in memory.
        return withContext(NonCancellable) {
            val intent = lockIntents.register(reason)
            try {
                val snapshot = requestLock(reason, requireUnlocked = false)
                    ?: return@withContext Result.success(Unit)
                cancelLeaseOperations(snapshot)
                transitionMutex.withLock {
                    completeLock(snapshot, reason, requireLeaseSettlement = false)
                }
            } finally {
                lockIntents.release(intent)
            }
        }
    }

    override suspend fun changeMasterPassword(
        currentPassword: SensitiveText,
        newPassword: SensitiveText,
    ): Result<Unit> = changeWrapping(currentPassword, newPassword, null, false)

    override suspend fun configureKdf(
        currentPassword: SensitiveText,
        settings: VaultKdfSettings,
        confirmDowngrade: Boolean,
    ): Result<Unit> = changeWrapping(currentPassword, currentPassword, settings, confirmDowngrade)

    private suspend fun changeWrapping(
        currentPassword: SensitiveText,
        newPassword: SensitiveText,
        requested: VaultKdfSettings?,
        confirmDowngrade: Boolean,
    ): Result<Unit> = withExclusiveSessionTransition {
        if (requested == null && !MasterPasswordPolicy.accepts(newPassword)) {
            return@withExclusiveSessionTransition Result.failure(
                IllegalArgumentException("New master password does not meet policy"),
            )
        }
        if (!MasterPasswordPolicy.acceptsExisting(currentPassword)) {
            return@withExclusiveSessionTransition Result.failure(
                IllegalArgumentException("Current master password length is invalid"),
            )
        }
        val activeVek = currentVek?.copyOf()
            ?: return@withExclusiveSessionTransition Result.failure(IllegalStateException("Vault must be unlocked"))
        if (_sessionState.value !is VaultSessionState.Unlocked) {
            cryptoEngine.secureWipe(activeVek)
            return@withExclusiveSessionTransition Result.failure(IllegalStateException("Vault must be unlocked"))
        }

        try {
            replacePasswordWrapping(activeVek, currentPassword, newPassword, requested, confirmDowngrade)
            Result.success(Unit)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Result.failure(IllegalStateException("Unable to change master password"))
        } finally {
            cryptoEngine.secureWipe(activeVek)
        }
    }

    private suspend fun replacePasswordWrapping(
        activeVek: ByteArray,
        currentPassword: SensitiveText,
        newPassword: SensitiveText,
        requested: VaultKdfSettings?,
        confirmDowngrade: Boolean,
    ) {
        val metadata = requireNotNull(vaultMetadataDao.get())
        validateMetadataForUnlock(metadata)
        require(authenticateCurrentPassword(metadata, currentPassword, activeVek))
        val updated = prepareReplacement(
            metadata, newPassword, activeVek, replacementParameters(metadata, requested, confirmDowngrade),
            verifyVaultKey(metadata, activeVek),
        )
        try {
            vaultMetadataDao.updateEncryptionParameters(
                salt = updated.argon2Salt,
                opsLimit = updated.argon2OpsLimit,
                memLimit = updated.argon2MemLimit,
                parallelism = updated.argon2Parallelism,
                wrappedVek = updated.wrappedVek,
                vekNonce = updated.vekNonce,
                verificationRecord = updated.encryptedVerificationRecord,
                verificationNonce = updated.verificationNonce,
                lastAccessedAt = requireNotNull(updated.lastAccessedAt),
            )
        } finally {
            updated.clearCryptoMaterial()
        }
    }

    /**
     * Compromise recovery for this slot. The caller supplies the active database and its attachment repository.
     * A successful rotation closes the session and causes previously enrolled biometric keys to fail verification.
     */
    suspend fun rotateMasterKeyAndPassword(
        currentPassword: SensitiveText,
        newPassword: SensitiveText,
        database: VaultDatabase,
        attachments: AttachmentRepositoryImpl? = null,
    ): Result<Long> = operationResult {
        require(MasterPasswordPolicy.acceptsExisting(currentPassword) && MasterPasswordPolicy.accepts(newPassword))
        val rotate: suspend () -> Long = {
            try {
                withExclusiveSessionTransition { rotateUnlocked(database, attachments, currentPassword, newPassword) }
            } finally {
                if (attachments != null) withContext(NonCancellable) {
                    // The durable DB reference set identifies orphan objects after either commit or rollback.
                    runCatching { attachments.reclaimRotationObjects() }
                }
            }
        }
        if (attachments == null) rotate() else attachments.withStableAttachments(rotate)
    }

    private suspend fun rotateUnlocked(
        database: VaultDatabase,
        attachments: AttachmentRepositoryImpl?,
        currentPassword: SensitiveText,
        newPassword: SensitiveText,
    ): Long {
        val oldVek = currentVek ?: throw VaultSessionLockedException()
        check(_sessionState.value is VaultSessionState.Unlocked)
        val lockGeneration = lockIntents.snapshotGeneration()
        val metadata = requireNotNull(vaultMetadataDao.get())
        validateMetadataForUnlock(metadata)
        require(authenticateCurrentPassword(metadata, currentPassword, oldVek))
        val generation = verifyVaultKey(metadata, oldVek)
        check(generation < Long.MAX_VALUE)
        val newVek = keyHierarchy.generateVEK().getOrThrow()
        val caller = currentCoroutineContext()
        try {
            check(!cryptoEngine.constantTimeEquals(oldVek, newVek))
            val params = Argon2Parameters(metadata.argon2OpsLimit, metadata.argon2MemLimit)
            val updated = prepareReplacement(metadata, newPassword, newVek, params, generation + 1)
            try {
                verifyReplacement(updated, newPassword, newVek, generation + 1)
                withContext(NonCancellable) {
                    database.useWriterConnection { connection ->
                        connection.immediateTransaction {
                            check(database.vaultMetadataDao().get() == metadata)
                            VaultRecordRekey(database, cryptoEngine, oldVek, newVek, metadata.vaultId)
                                .run(attachments) {
                                    caller.ensureActive()
                                    lockIntents.verify(lockGeneration)
                                }
                            SyncCheckpointTable.rekey(connection, cryptoEngine, oldVek, newVek)
                            McpTokenSlotTable.clear(connection)
                            database.vaultMetadataDao().update(updated)
                            BackupGenerationAnchor(database).advance(metadata.vaultId)
                            caller.ensureActive()
                            lockIntents.verify(lockGeneration)
                        }
                    }
                    currentVek = null
                    credentialSessionData = null
                    _sessionState.value = VaultSessionState.Locked()
                    cryptoEngine.secureWipe(oldVek)
                }
            } finally {
                updated.clearCryptoMaterial()
            }
            return generation + 1
        } finally {
            cryptoEngine.secureWipe(newVek)
        }
    }

    private suspend fun verifyReplacement(
        updated: VaultMetadataEntity,
        password: SensitiveText,
        newVek: ByteArray,
        generation: Long,
    ) {
        val unwrapped = unwrapVaultKey(updated, password)
        try {
            check(cryptoEngine.constantTimeEquals(unwrapped, newVek))
            check(verifyVaultKey(updated, unwrapped) == generation)
        } finally {
            cryptoEngine.secureWipe(unwrapped)
        }
    }

    private suspend fun prepareReplacement(
        metadata: VaultMetadataEntity,
        newPassword: SensitiveText,
        targetVek: ByteArray,
        params: Argon2Parameters,
        generation: Long,
    ): VaultMetadataEntity {
        var newPasswordBytes: ByteArray? = null
        var newDerived: DerivedKey? = null
        var verificationData: ByteArray? = null
        var newSalt: ByteArray? = null
        var wrappedVek: WrappedKey? = null
        var encryptedVerification: EncryptedData? = null
        try {
            newSalt = cryptoEngine.generateRandom(ARGON2_SALT_BYTES).getOrThrow()
            newPasswordBytes = newPassword.toUtf8ByteArray()
            newDerived = cryptoEngine.deriveKey(
                newPasswordBytes, newSalt, params.opsLimit, params.memLimit,
            ).getOrThrow()
            val wrapped = keyHierarchy.wrapVEK(targetVek, newDerived.key).getOrThrow()
            wrappedVek = wrapped
            verificationData = cryptoEngine.generateRandom(VERIFICATION_BYTES).getOrThrow()
            if (generation > 0L) {
                Buffer().writeLong(GENERATION_MAGIC).writeLong(generation).readByteArray().copyInto(verificationData)
            }
            val verification = cryptoEngine.encrypt(
                verificationData, targetVek, VERIFICATION_AAD.encodeToByteArray(),
            ).getOrThrow()
            encryptedVerification = verification
            return metadata.copy(
                argon2Salt = newSalt.copyOf(),
                argon2OpsLimit = params.opsLimit,
                argon2MemLimit = params.memLimit,
                wrappedVek = wrapped.ciphertext.copyOf(),
                vekNonce = wrapped.nonce.copyOf(),
                encryptedVerificationRecord = CryptoEnvelope.encode(verification),
                verificationNonce = verification.nonce.copyOf(),
                lastAccessedAt = Clock.System.now().toEpochMilliseconds(),
            )
        } finally {
            newPasswordBytes?.let(cryptoEngine::secureWipe)
            newDerived?.clear()
            verificationData?.let(cryptoEngine::secureWipe)
            newSalt?.let(cryptoEngine::secureWipe)
            wrappedVek?.clear()
            encryptedVerification?.clear()
        }
    }

    override suspend fun getMetadata(): Result<VaultMetadata> = operationResult {
        val entity = vaultMetadataDao.get()
            ?: throw IllegalStateException("Vault does not exist")
        validateMetadataForUnlock(entity)
        VaultMetadata(
            id = VaultId(entity.vaultId),
            formatVersion = entity.vaultFormatVersion,
            createdAt = Instant.fromEpochMilliseconds(entity.createdAt),
            lastAccessedAt = entity.lastAccessedAt?.let(Instant::fromEpochMilliseconds),
            entryCount = entity.entryCount,
        )
    }

    override suspend fun <T> withUnlockedSession(block: suspend (ByteArray) -> T): T = coroutineScope {
        // Run caller work in a dedicated child. Lock can revoke that child
        // without cancelling the unrelated coroutine that requested locking.
        async(start = CoroutineStart.UNDISPATCHED) {
            operationMutex.withLock {
                val operation = requireNotNull(currentCoroutineContext()[Job])
                val lease = acquireSessionLease(operation)
                try {
                    val result = withContext(lease.credentialData) { block(lease.key) }
                    currentCoroutineContext().ensureActive()
                    sessionMutex.withLock {
                        if (lease.revoked) throw VaultSessionLockedException()
                    }
                    result
                } finally {
                    releaseSessionLease(lease)
                }
            }
        }.await()
    }

    override suspend fun <T> lockAndRun(
        reason: LockReason,
        block: suspend () -> T,
    ): T {
        cancelBiometricPromptBeforeLock()
        var transitionAcquired = false
        var lockIntent: LockIntentTracker.Intent? = null
        try {
            withContext(NonCancellable) {
                lockIntent = lockIntents.register(reason)
                val snapshot = requestLock(reason, requireUnlocked = true)
                    ?: throw VaultSessionLockedException()
                cancelLeaseOperations(snapshot)
                transitionMutex.lock()
                transitionAcquired = true
                completeLock(snapshot, reason, requireLeaseSettlement = true).getOrThrow()
            }
            return operationMutex.withLock { block() }
        } finally {
            try {
                lockIntent?.let { intent ->
                    withContext(NonCancellable) { lockIntents.release(intent) }
                }
            } finally {
                if (transitionAcquired) transitionMutex.unlock()
            }
        }
    }

    private fun cancelBiometricPromptBeforeLock() {
        // Locking must remain fail-closed even if a platform cancellation API
        // itself fails. The session transition still proceeds and wipes the
        // repository-owned key as soon as any active lease settles.
        runCatching { biometricPromptController.cancelActive() }
    }

    internal fun isUnlocked(): Boolean = _sessionState.value is VaultSessionState.Unlocked && currentVek != null

    private suspend fun acquireSessionLease(operation: Job): SessionLease = sessionMutex.withLock {
        if (_sessionState.value !is VaultSessionState.Unlocked) {
            throw VaultSessionLockedException()
        }
        val leasedVek = currentVek?.copyOf()
            ?: throw VaultSessionLockedException()
        val lease = SessionLease(++nextLeaseId, leasedVek, operation, requireNotNull(credentialSessionData))
        activeLeases[lease.id] = lease
        lease
    }

    private suspend fun releaseSessionLease(lease: SessionLease) {
        withContext(NonCancellable) {
            sessionMutex.withLock {
                wipeSessionLeaseLocked(lease)
            }
        }
        lease.wipeFailure?.let { throw it }
    }

    @Suppress("TooGenericExceptionCaught") // Every wipe attempt must still retire and signal the lease.
    private fun wipeSessionLeaseLocked(lease: SessionLease) {
        if (activeLeases[lease.id] !== lease) return
        try {
            cryptoEngine.secureWipe(lease.key)
        } catch (error: Throwable) {
            lease.wipeFailure = error
        } finally {
            activeLeases.remove(lease.id)
            lease.released.complete(Unit)
        }
    }

    @Suppress("TooGenericExceptionCaught") // A wipe failure must not prevent lease cancellation or terminal lock.
    private suspend fun requestLock(
        reason: LockReason,
        requireUnlocked: Boolean,
    ): LockSnapshot? = sessionMutex.withLock {
        if (requireUnlocked &&
            (_sessionState.value !is VaultSessionState.Unlocked || currentVek == null)
        ) {
            throw VaultSessionLockedException()
        }
        if (!requireUnlocked && currentVek == null && _sessionState.value is VaultSessionState.Locked) {
            _sessionState.value = VaultSessionState.Locked(reason)
            return@withLock null
        }
        _sessionState.value = VaultSessionState.Locking(reason)
        val repositoryKey = currentVek
        credentialSessionData = null
        currentVek = null
        var wipeFailure: Throwable? = null
        try {
            repositoryKey?.let(cryptoEngine::secureWipe)
        } catch (error: Throwable) {
            wipeFailure = error
        }
        val leases = activeLeases.values.toList()
        leases.forEach { it.revoked = true }
        LockSnapshot(leases, wipeFailure)
    }

    private fun cancelLeaseOperations(snapshot: LockSnapshot) {
        val lockCancellation = CancellationException("Vault session is locking")
        snapshot.leases.map(SessionLease::operation).distinct().forEach { operation ->
            operation.cancel(lockCancellation)
        }
    }

    private suspend fun completeLock(
        snapshot: LockSnapshot,
        reason: LockReason,
        requireLeaseSettlement: Boolean,
    ): Result<Unit> {
        /*
         * No transition can start while this completes, but lease cleanup only
         * needs sessionMutex and therefore remains able to make progress.
         */
        val settled = withTimeoutOrNull(LEASE_CANCELLATION_TIMEOUT_MILLIS) {
            snapshot.leases.forEach { it.released.await() }
            true
        } == true

        sessionMutex.withLock {
            if (!settled) {
                // A caller may suppress cancellation or be stuck in blocking
                // platform code. Revoke its actual leased array at the hard
                // deadline rather than allowing lock to wait indefinitely.
                snapshot.leases.forEach(::wipeSessionLeaseLocked)
            }
            snapshot.leases.firstNotNullOfOrNull(SessionLease::wipeFailure)?.let { failure ->
                if (snapshot.wipeFailure == null) snapshot.wipeFailure = failure
            }
            _sessionState.value = VaultSessionState.Locked(reason)
        }

        return if (snapshot.wipeFailure == null && (settled || !requireLeaseSettlement)) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Unable to lock vault"))
        }
    }

    private data class LockSnapshot(
        val leases: List<SessionLease>,
        var wipeFailure: Throwable?,
    )

    private fun preemptedUnlockResult(): Result<SessionId> =
        Result.failure(IllegalStateException("Unlock was superseded by a lock request"))

    private suspend fun <T> withExclusiveSessionTransition(block: suspend () -> T): T =
        transitionMutex.withLock {
            operationMutex.withLock {
                sessionMutex.withLock { block() }
            }
        }

    private suspend inline fun <T> operationResult(crossinline block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Result.failure(IllegalStateException("Vault operation failed"))
        }

    private suspend fun unwrapVaultKey(
        metadata: VaultMetadataEntity,
        password: SensitiveText,
    ): ByteArray {
        var passwordBytes: ByteArray? = null
        var derivedKey: DerivedKey? = null
        return try {
            passwordBytes = password.toUtf8ByteArray()
            derivedKey = cryptoEngine.deriveKey(
                password = passwordBytes,
                salt = metadata.argon2Salt,
                opsLimit = metadata.argon2OpsLimit,
                memLimit = metadata.argon2MemLimit,
            ).getOrThrow()
            keyHierarchy.unwrapVEK(
                WrappedKey(
                    ciphertext = CryptoEnvelope.normalize(metadata.wrappedVek),
                    nonce = metadata.vekNonce,
                ),
                derivedKey.key,
            ).getOrThrow()
        } finally {
            passwordBytes?.let { cryptoEngine.secureWipe(it) }
            derivedKey?.clear()
        }
    }

    private suspend fun verifyVaultKey(metadata: VaultMetadataEntity, vaultKey: ByteArray): Long {
        var verificationPlaintext: ByteArray? = null
        try {
            verificationPlaintext = cryptoEngine.decrypt(
                ciphertext = CryptoEnvelope.normalize(metadata.encryptedVerificationRecord),
                nonce = metadata.verificationNonce,
                key = vaultKey,
                associatedData = VERIFICATION_AAD.encodeToByteArray(),
            ).getOrThrow()
            if (verificationPlaintext.size != VERIFICATION_BYTES) {
                throw InvalidVerificationPlaintextException()
            }
            val generation = Buffer().write(verificationPlaintext, 0, 2 * Long.SIZE_BYTES)
            return if (generation.readLong() == GENERATION_MAGIC) generation.readLong().coerceAtLeast(0L) else 0L
        } finally {
            verificationPlaintext?.let { cryptoEngine.secureWipe(it) }
        }
    }

    // Only explicit authentication or verification-plaintext rejection invalidates
    // an enrolled key. Provider/initialization failures must leave enrollment intact.
    private suspend fun verifyBiometricVaultKey(metadata: VaultMetadataEntity, vaultKey: ByteArray) {
        try {
            verifyVaultKey(metadata, vaultKey)
        } catch (_: CiphertextAuthenticationException) {
            throw BiometricVaultKeyRejectedException()
        } catch (_: InvalidVerificationPlaintextException) {
            throw BiometricVaultKeyRejectedException()
        }
    }

    private class InvalidVerificationPlaintextException : IllegalArgumentException("Invalid verification plaintext")

    private suspend fun openSession(vaultKey: ByteArray, expectedLockGeneration: Long): SessionId {
        require(vaultKey.size == VEK_BYTES)
        lockIntents.verify(expectedLockGeneration)
        vaultMetadataDao.updateLastAccessed(Clock.System.now().toEpochMilliseconds())
        return lockIntents.commit(expectedLockGeneration) {
            val sessionId = SessionId("session-${kotlin.uuid.Uuid.random()}")
            credentialSessionData = CredentialSessionData()
            currentVek = vaultKey.copyOf()
            _sessionState.value = VaultSessionState.Unlocked(sessionId)
            sessionId
        }
    }

    private fun validateMetadataForUnlock(metadata: VaultMetadataEntity) {
        require(metadata.id == 1)
        metadata.vaultId.requireRecordIdentifier("Vault ID")
        require(metadata.vaultFormatVersion in MIN_VAULT_FORMAT_VERSION..MAX_VAULT_FORMAT_VERSION)
        require(metadata.cryptoFormatVersion == CRYPTO_FORMAT_VERSION)
        require(metadata.argon2AlgorithmId == ARGON2_ALGORITHM_ID)
        require(metadata.argon2Salt.size == ARGON2_SALT_BYTES)
        require(metadata.argon2OpsLimit in MIN_ARGON2_OPS..MAX_ARGON2_OPS)
        require(metadata.argon2MemLimit in MIN_ARGON2_MEM..MAX_ARGON2_MEM)
        require(metadata.argon2Parallelism == SUPPORTED_ARGON2_PARALLELISM)
        requireFixedSecretPayload(metadata.wrappedVek)
        require(metadata.vekNonce.size == NONCE_BYTES)
        requireFixedSecretPayload(metadata.encryptedVerificationRecord)
        require(metadata.verificationNonce.size == NONCE_BYTES)
        require(metadata.entryCount >= 0)
    }

    private fun requireFixedSecretPayload(payload: ByteArray) {
        require(payload.size in FIXED_SECRET_ENVELOPE_BYTES..MAX_FIXED_SECRET_ENVELOPE_BYTES)
        require(CryptoEnvelope.isSupportedPayload(payload))
        require(CryptoEnvelope.normalize(payload).size == FIXED_SECRET_ENVELOPE_BYTES)
    }

    private suspend fun replacementParameters(
        stored: VaultMetadataEntity,
        requested: VaultKdfSettings?,
        confirmDowngrade: Boolean,
    ): Argon2Parameters {
        if (requested != null) {
            val params = Argon2Parameters(requested.iterations, requested.memoryKiB * 1024)
            require(confirmDowngrade || (params.opsLimit >= stored.argon2OpsLimit &&
                params.memLimit >= stored.argon2MemLimit))
            return params
        }
        val measured = cryptoEngine.benchmarkArgon2().safeForVault()
        return Argon2Parameters(maxOf(stored.argon2OpsLimit, measured.opsLimit),
            maxOf(stored.argon2MemLimit, measured.memLimit))
    }

    private fun Argon2Parameters.safeForVault(): Argon2Parameters =
        copy(
            opsLimit = opsLimit.coerceIn(3, MAX_ARGON2_OPS),
            memLimit = memLimit.coerceIn(64 * 1024 * 1024, MAX_ARGON2_MEM),
        )

    private fun VaultMetadataEntity.clearCryptoMaterial() {
        argon2Salt.fill(0)
        wrappedVek.fill(0)
        vekNonce.fill(0)
        encryptedVerificationRecord.fill(0)
        verificationNonce.fill(0)
    }
}

/**
 * Minimal session boundary used by encrypted repositories. The session owns
 * and wipes the leased key copy after [withUnlockedSession] completes.
 */
interface VaultSessionManager {
    suspend fun <T> withUnlockedSession(block: suspend (ByteArray) -> T): T
    suspend fun <T> lockAndRun(reason: LockReason, block: suspend () -> T): T

    /**
     * Verifies a candidate against the active vault without retaining or
     * exposing the plaintext master password.
     */
    suspend fun matchesMasterPassword(candidate: SensitiveText): Boolean
}

internal class VaultSessionLockedException : IllegalStateException("Vault not unlocked")

/** In-memory, repository-bound admission; never derive a replacement after OS authentication. */
internal class BiometricUnlockAttempt internal constructor(
    internal val repositoryIdentity: Any,
    internal val lockGeneration: Long,
)

internal class BiometricVaultKeyRejectedException : IllegalStateException("Biometric vault key was rejected")

private class LockIntentTracker {
    private val mutex = Mutex()
    private var generation = 0L
    private var nextIntentId = 0L
    private val pending = linkedMapOf<Long, LockReason>()

    data class Intent(val id: Long)

    suspend fun register(reason: LockReason): Intent = mutex.withLock {
        generation++
        Intent(id = ++nextIntentId).also { pending[it.id] = reason }
    }

    suspend fun release(intent: Intent) = mutex.withLock {
        check(pending.remove(intent.id) != null) { "Lock intent was already released" }
    }

    suspend fun snapshotGeneration(): Long = mutex.withLock {
        pending.values.lastOrNull()?.let { throw UnlockPreemptedException(it) }
        generation
    }

    suspend fun verify(expectedGeneration: Long) = mutex.withLock {
        requireCurrentGeneration(expectedGeneration)
    }

    suspend fun <T> commit(expectedGeneration: Long, block: () -> T): T = mutex.withLock {
        requireCurrentGeneration(expectedGeneration)
        block()
    }

    private fun requireCurrentGeneration(expectedGeneration: Long) {
        if (generation != expectedGeneration || pending.isNotEmpty()) {
            throw UnlockPreemptedException(pending.values.lastOrNull())
        }
    }
}

private class UnlockPreemptedException(val reason: LockReason?) : IllegalStateException("Unlock preempted")
