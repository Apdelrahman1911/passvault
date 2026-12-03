package com.passvault.core.database.repository

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.crypto.PaddedPayload
import com.passvault.core.database.dao.AttachmentDao
import com.passvault.core.database.dao.CredentialDao
import com.passvault.core.database.dao.FolderDao
import com.passvault.core.database.entity.CredentialTagCrossRef
import com.passvault.core.database.dao.PasswordHistoryDao
import com.passvault.core.database.dao.TagDao
import com.passvault.core.database.attachment.AttachmentFilenameRead
import com.passvault.core.database.attachment.AttachmentLifecycleManager
import com.passvault.core.database.attachment.DatabaseOnlyAttachmentLifecycleManager
import com.passvault.core.database.attachment.AttachmentStorageKind
import com.passvault.core.database.attachment.readAttachmentFilename
import com.passvault.core.database.attachment.requireStableStorageKind
import com.passvault.core.database.entity.AttachmentRecordEntity
import com.passvault.core.database.entity.CredentialRecordEntity
import com.passvault.core.database.entity.CredentialSummaryProjection
import com.passvault.core.database.entity.PasswordHistoryRecordEntity
import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.AttachmentAvailability
import com.passvault.core.domain.model.AttachmentMetadata
import com.passvault.core.domain.model.Credential
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialSummary
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.repository.CredentialHealthInput
import com.passvault.core.domain.repository.CredentialTotpInput
import com.passvault.core.domain.repository.CredentialTotpInputLease
import com.passvault.core.domain.repository.AttachmentPolicy
import com.passvault.core.domain.model.CustomField
import com.passvault.core.domain.model.CustomFieldId
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.model.PasswordHistoryEntry
import com.passvault.core.domain.model.PasswordScore
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.TagId
import com.passvault.core.domain.model.TotpAlgorithm
import com.passvault.core.domain.model.TotpConfiguration
import com.passvault.core.domain.model.UrlValue
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.core.domain.repository.CredentialTotpRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Repository implementation for credential operations.
 * Handles encryption/decryption and database operations.
 */
@Suppress(
    "LargeClass",
    "TooManyFunctions",
) // Keeping authenticated decoding, validation, and secret cleanup in one boundary limits plaintext ownership.
class CredentialRepositoryImpl(
    private val isSensitiveAccountWithHosts: (CredentialId, Set<String>) -> Boolean,
    private val credentialDao: CredentialDao,
    private val folderDao: FolderDao,
    private val tagDao: TagDao,
    private val attachmentDao: AttachmentDao,
    private val passwordHistoryDao: PasswordHistoryDao,
    private val cryptoEngine: CryptoEngine,
    private val sessionManager: VaultSessionManager,
    private val attachmentLifecycleManager: AttachmentLifecycleManager = DatabaseOnlyAttachmentLifecycleManager,
) : CredentialRepository, CredentialTotpRepository {

    constructor(
        credentialDao: CredentialDao,
        folderDao: FolderDao,
        tagDao: TagDao,
        attachmentDao: AttachmentDao,
        passwordHistoryDao: PasswordHistoryDao,
        cryptoEngine: CryptoEngine,
        sessionManager: VaultSessionManager,
        attachmentLifecycleManager: AttachmentLifecycleManager = DatabaseOnlyAttachmentLifecycleManager,
        isSensitiveAccount: (CredentialId) -> Boolean = { false },
    ) : this(
        { id, _ -> isSensitiveAccount(id) },
        credentialDao, folderDao, tagDao, attachmentDao, passwordHistoryDao, cryptoEngine,
        sessionManager, attachmentLifecycleManager,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // ==================== Domain Model Serialization ====================

    @Serializable
    private data class Routing(
        val vault: String,
        val type: String,
        val folder: String?,
        val favorite: Boolean,
        val createdAt: Long,
        val updatedAt: Long,
        val lastUsedAt: Long?,
    ) {
        override fun toString() = "Routing([REDACTED])"
    }

    @Serializable
    private data class SummaryPayload(
        val title: String,
        val usernameHint: String?,
        val emailHint: String?,
        val passwordHealth: SerializedPasswordHealth = SerializedPasswordHealth(),
        val expiresAtEpochMillis: Long? = null,
        val routing: Routing? = null,
    ) {
        override fun toString(): String = "SummaryPayload([REDACTED])"
    }

    @Serializable
    private data class SecretPayload(
        val username: String?,
        val email: String?,
        val password: String?,
        val urls: List<String>,
        val notes: String?,
        val recoveryCodes: List<String>,
        val apiKeys: List<String>,
        val licenseKeys: List<String>,
        val customFields: List<SerializedCustomField>,
        val totp: SerializedTotp? = null,
        val passwordChangedAtEpochMillis: Long? = null,
    ) {
        override fun toString(): String = "SecretPayload([REDACTED])"
    }

    /**
     * Narrow decoder used by password-health analysis. Unknown secret fields
     * are skipped instead of being materialized into additional Strings.
     */
    @Serializable
    private data class HealthSecretPayload(
        val totp: TotpPresence? = null,
        val urls: List<String> = emptyList(),
        val username: String? = null,
        val email: String? = null,
        val password: String? = null,
        val passwordChangedAtEpochMillis: Long? = null,
    ) {
        override fun toString(): String = "HealthSecretPayload([REDACTED])"
    }

    @Serializable
    private class TotpPresence {
        override fun toString(): String = "TotpPresence([REDACTED])"
    }

    /** Narrow decoder for the all-accounts authenticator screen. */
    @Serializable
    private data class TotpDisplaySecretPayload(
        val username: String? = null,
        val email: String? = null,
        val totp: SerializedTotp? = null,
    ) {
        override fun toString(): String = "TotpDisplaySecretPayload([REDACTED])"
    }

    @Serializable
    private data class PasswordStatePayload(
        val password: String? = null,
        val passwordChangedAtEpochMillis: Long? = null,
    ) {
        override fun toString(): String = "PasswordStatePayload([REDACTED])"
    }

    private data class PersistedPasswordState(
        val password: SensitiveText?,
        val changedAtEpochMillis: Long?,
    )

    private data class CredentialSavePlan(
        val credential: Credential,
        val passwordChangedAtEpochMillis: Long?,
        val previousPasswordForHistory: SensitiveText?,
        val isUpdate: Boolean,
    )

    private data class CredentialRelations(
        val tagIds: Set<TagId>,
        val attachments: List<AttachmentMetadata>,
        val passwordHistory: List<PasswordHistoryEntry>,
    )

    @Serializable
    private data class SerializedCustomField(
        val id: String,
        val name: String,
        val value: String,
        val isSecret: Boolean,
    ) {
        override fun toString(): String = "SerializedCustomField([REDACTED])"
    }

    @Serializable
    private data class SerializedPasswordHealth(
        val score: String = PasswordScore.UNKNOWN.name,
        val isDuplicate: Boolean = false,
        val isWeak: Boolean = false,
        val isOld: Boolean = false,
        val ageDays: Int? = null,
    ) {
        override fun toString(): String = "SerializedPasswordHealth([REDACTED])"
    }

    @Serializable
    private data class SerializedTotp(
        val secret: String,
        val issuer: String? = null,
        val accountName: String? = null,
        val algorithm: String = TotpAlgorithm.SHA1.name,
        val digits: Int = DEFAULT_TOTP_DIGITS,
        val periodSeconds: Int = DEFAULT_TOTP_PERIOD_SECONDS,
    ) {
        override fun toString(): String = "SerializedTotp([REDACTED])"
    }

    // ==================== Read Operations ====================

    override suspend fun getAllSummaries(): Result<List<CredentialSummary.Decrypted>> {
        return repositoryResult {
            sessionManager.withUnlockedSession { vek ->
                val projections = credentialDao.getAllSummaries()
                val tagsByCredential = if (projections.isEmpty()) {
                    emptyMap()
                } else {
                    // Room expands one bind parameter per ID. Keep each query below even
                    // SQLite's historical 999-variable limit, regardless of vault size.
                    projections.chunked(TAG_LOOKUP_BATCH_SIZE)
                        .flatMap { batch ->
                            credentialDao.getTagCrossRefsForCredentials(batch.map { it.id })
                        }
                        .groupBy(
                            keySelector = { it.credentialId },
                            valueTransform = { TagId(it.tagId) },
                        )
                }
                val vault = if (projections.isEmpty()) null else credentialDao.routingVaultId()
                projections.map { projection ->
                    decryptSummary(
                        projection = projection,
                        vek = vek,
                        tagIds = tagsByCredential[projection.id].orEmpty().toSet(),
                        vault = vault,
                    )
                }
            }
        }
    }

    override suspend fun getById(id: CredentialId): Result<Credential?> {
        var produced: Credential? = null
        var delivered = false
        try {
            val result = repositoryResult {
                sessionManager.withUnlockedSession { vek ->
                    id.value.requireRecordIdentifier("Credential ID")
                    val entity = credentialDao.getById(id.value)
                        ?: return@withUnlockedSession null
                    if (entity.type == "pv6:item") return@withUnlockedSession null
                    sessionData().observe(id.value)
                    decryptCredential(entity, vek).also { produced = it }
                }
            }
            delivered = result.isSuccess
            return result
        } finally {
            // The session wrapper can reject a completed result during revocation,
            // cancellation or lease release. The consumer does not own it yet.
            if (!delivered) produced?.clearSensitiveValues()
        }
    }

    // ==================== Write Operations ====================

    override suspend fun save(credential: Credential): Result<CredentialId> {
        return repositoryResult {
            sessionManager.withUnlockedSession { vek ->
                val now = Clock.System.now()
                val plan = prepareCredentialSave(credential, vek, now)
                try {
                    val entity = encryptCredential(
                        credential = plan.credential,
                        vek = vek,
                        now = now,
                        passwordChangedAtEpochMillis = plan.passwordChangedAtEpochMillis,
                    )
                    val history = plan.previousPasswordForHistory?.let { previousPassword ->
                        encryptPasswordHistory(credential.id, previousPassword, vek, now)
                    }

                    // Room may commit before cancellation reaches the suspended caller.
                    sessionData().invalidate(credential.id.value)
                    credentialDao.updateCredentialWithTagsAndHistory(
                        entity,
                        plan.credential.tagIds.map { it.value },
                        history,
                        requireExisting = plan.isUpdate,
                        requiredVaultFormatVersion = plan.credential.totp?.let { TOTP_VAULT_FORMAT_VERSION },
                    )

                    sessionData().observe(credential.id.value)
                    credential.id
                } finally {
                    plan.previousPasswordForHistory?.clear()
                }
            }
        }
    }

    override suspend fun delete(id: CredentialId): Result<Unit> {
        return repositoryResult {
            id.value.requireRecordIdentifier("Credential ID")
            attachmentLifecycleManager.deleteCredentialAndAttachments(id.value, sessionManager) {
                if (credentialDao.exists(id.value)) {
                    require(credentialDao.legacyExists(id.value))
                    val data = sessionData()
                    data.observe(id.value)
                    data.invalidate(id.value)
                    credentialDao.deleteCredentialAndRefreshCount(id.value)
                }
            }
        }
    }

    override suspend fun updateFavorite(id: CredentialId, isFavorite: Boolean): Result<Unit> =
        updateRouting(id) { it.copy(isFavorite = isFavorite) }

    override suspend fun moveToFolder(id: CredentialId, folderId: FolderId?): Result<Unit> =
        updateRouting(id) {
            folderId?.value?.requireRecordIdentifier("Folder ID")
            require(folderId == null || folderDao.exists(folderId.value))
            it.copy(folderId = folderId?.value)
        }

    override suspend fun addTag(id: CredentialId, tagId: TagId): Result<Unit> {
        return repositoryResult {
            sessionManager.withUnlockedSession {
                id.value.requireRecordIdentifier("Credential ID")
                tagId.value.requireRecordIdentifier("Tag ID")
                require(credentialDao.legacyExists(id.value)) { "Credential not found" }
                require(tagDao.exists(tagId.value)) { "Credential tag does not exist" }
                val existingTags = credentialDao.getTagCrossRefsForCredential(id.value)
                require(
                    existingTags.any { it.tagId == tagId.value } || existingTags.size < MAX_TAG_COUNT,
                ) { "Credential tag limit reached" }
                sessionData().invalidate(id.value)
                credentialDao.addTagCrossRef(
                    CredentialTagCrossRef(credentialId = id.value, tagId = tagId.value),
                )
            }
        }
    }

    override suspend fun removeTag(id: CredentialId, tagId: TagId): Result<Unit> {
        return repositoryResult {
            sessionManager.withUnlockedSession {
                id.value.requireRecordIdentifier("Credential ID")
                tagId.value.requireRecordIdentifier("Tag ID")
                require(credentialDao.legacyExists(id.value)) { "Credential not found" }
                sessionData().invalidate(id.value)
                credentialDao.removeTagCrossRef(id.value, tagId.value)
            }
        }
    }

    override suspend fun recordUsage(id: CredentialId, timestamp: Instant): Result<Unit> =
        updateRouting(id) { it.copy(lastUsedAt = timestamp.toEpochMilliseconds()) }

    private suspend fun updateRouting(
        id: CredentialId,
        transform: suspend (CredentialRecordEntity) -> CredentialRecordEntity,
    ): Result<Unit> = repositoryResult {
        sessionManager.withUnlockedSession { vek ->
            id.value.requireRecordIdentifier("Credential ID")
            val entity = requireNotNull(credentialDao.getById(id.value))
            require(entity.type != "pv6:item")
            val updated = transform(entity)
            val vault = credentialDao.healthVaultId()
            val key = deriveRecordKey(vek, "record:${entity.id}")
            try {
                val aad = credentialAssociatedData(entity.id, "summary")
                val plain = decryptPayload(entity.summaryPayload, entity.summaryNonce, key, aad)
                val summary = try {
                    json.decodeFromString<SummaryPayload>(plain.decodeUtf8Strict())
                } finally {
                    plain.fill(0)
                }
                verifyRouting(summary.routing, entity.routing(vault))
                val bytes = json.encodeToString(summary.copy(routing = updated.routing(vault))).encodeToByteArray()
                try {
                    val encrypted = PaddedPayload.encrypt(
                        cryptoEngine, bytes, key, aad, MAX_CREDENTIAL_PLAINTEXT_BYTES,
                    ).getOrThrow()
                    try {
                        credentialDao.replaceCredentialRouting(
                            updated.copy(
                                summaryPayload = CryptoEnvelope.encode(encrypted), summaryNonce = encrypted.nonce,
                            ),
                        )
                        sessionData().invalidate(id.value)
                    } finally {
                        encrypted.clear()
                    }
                } finally {
                    bytes.fill(0)
                }
            } finally {
                key.fill(0)
            }
        }
    }

    private suspend fun encryptPasswordHistory(
        id: CredentialId,
        password: SensitiveText,
        vek: ByteArray,
        changedAt: Instant,
    ): PasswordHistoryRecordEntity {
        val historyId = kotlin.uuid.Uuid.random().toString()
        val recordKey = deriveRecordKey(vek, "history:$historyId")
        var passwordBytes: ByteArray? = null
        var encryptedPassword: EncryptedData? = null
        return try {
            val encodedPassword = password.toUtf8ByteArray()
            passwordBytes = encodedPassword
            val encrypted = PaddedPayload.encrypt(
                cryptoEngine = cryptoEngine,
                plaintext = encodedPassword,
                key = recordKey,
                associatedData = historyAssociatedData(historyId, id.value),
                maxPlaintextBytes = MAX_SENSITIVE_UTF8_BYTES,
            ).getOrThrow()
            encryptedPassword = encrypted
            PasswordHistoryRecordEntity(
                id = historyId,
                credentialId = id.value,
                encryptedPassword = CryptoEnvelope.encode(encrypted),
                passwordNonce = encrypted.nonce.copyOf(),
                changedAt = changedAt.toEpochMilliseconds(),
            )
        } finally {
            encryptedPassword?.clear()
            passwordBytes?.let { cryptoEngine.secureWipe(it) }
            cryptoEngine.secureWipe(recordKey)
        }
    }

    override suspend fun getCredentialsForHealthAnalysis(): Result<List<CredentialHealthInput>> {
        val owner = currentCoroutineContext()[Job]
        val inputs = mutableListOf<CredentialHealthInput>()
        var delivered = false
        try {
            val result = repositoryResult {
                sessionManager.withUnlockedSession { vek ->
                    val entities = credentialDao.getLoginsForHealthAnalysis()
                    for (batch in entities.chunked(TAG_LOOKUP_BATCH_SIZE)) {
                        appendHealthBatch(batch, vek, inputs)
                    }
                    appendExpiringSummaries(vek, inputs)
                    appendTypedHealth(credentialDao, cryptoEngine, vek, inputs, isSensitiveAccountWithHosts)
                    rememberScan(owner, entities)
                    inputs
                }
            }
            delivered = result.isSuccess
            return result
        } finally {
            // Own partial and complete batches until the outer session handoff succeeds.
            if (!delivered) inputs.forEach { it.clearSensitiveValues() }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Every copied TOTP secret is cleared if the batch fails.
    override suspend fun getCredentialsForTotpDisplay(): Result<CredentialTotpInputLease> {
        val callerJob = currentCoroutineContext()[Job]
            ?: return Result.failure(IllegalStateException("A TOTP input lease requires a coroutine Job"))
        var lease: CredentialTotpInputLease? = null
        var returnedSuccessfully = false
        try {
            val result = repositoryResult {
                sessionManager.withUnlockedSession { vek ->
                    val inputs = mutableListOf<CredentialTotpInput>()
                    try {
                        loadTotpInputs(vek, inputs)
                        CredentialTotpInputLease.ownedByCoroutine(
                            inputs.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }),
                            callerJob,
                        ).also { lease = it }
                    } catch (error: Exception) {
                        inputs.forEach(CredentialTotpInput::clear)
                        throw error
                    }
                }
            }
            returnedSuccessfully = result.isSuccess
            return result
        } finally {
            if (!returnedSuccessfully) lease?.clear()
        }
    }

    private suspend fun appendExpiringSummaries(vek: ByteArray, inputs: MutableList<CredentialHealthInput>) {
        var after = ""
        while (true) {
            val page = credentialDao.nonLoginHealthPage(after, TAG_LOOKUP_BATCH_SIZE)
            if (page.isEmpty()) return
            val tags = credentialDao.getTagCrossRefsForCredentials(page.map { it.id }).groupBy { it.credentialId }
            for (row in page) {
                val summary = decryptSummary(row, vek, tags[row.id].orEmpty().mapTo(mutableSetOf()) { TagId(it.tagId) })
                val expiry = summary.expiresAt ?: continue
                inputs += CredentialHealthInput(
                    id = summary.id, type = summary.type, title = summary.title,
                    username = null, email = null, password = null, isFavorite = summary.isFavorite,
                    folderId = summary.folderId, tagIds = summary.tagIds, createdAt = summary.createdAt,
                    updatedAt = summary.updatedAt, lastUsedAt = summary.lastUsedAt,
                    passwordHealth = summary.passwordHealth, passwordChangedAt = null, expiresAt = expiry,
                )
            }
            after = page.last().id
        }
    }

    private suspend fun appendHealthBatch(
        batch: List<CredentialRecordEntity>,
        vek: ByteArray,
        inputs: MutableList<CredentialHealthInput>,
    ) {
        val tags = credentialDao.getTagCrossRefsForCredentials(batch.map { it.id }).groupBy { it.credentialId }
        val legacy = mutableMapOf<String, Int>()
        for (entity in batch) {
            val tagIds = tags[entity.id].orEmpty().mapTo(mutableSetOf()) { TagId(it.tagId) }
            require(tagIds.size <= MAX_TAG_COUNT)
            val input = decryptHealthInput(entity, vek, tagIds)
            inputs += input
            if (input.password?.isNotEmpty() == true && input.passwordChangedAt == null) {
                legacy[entity.id] = inputs.lastIndex
            }
        }
        if (legacy.isNotEmpty()) {
            val history = passwordHistoryDao.latestChanges(legacy.keys.toList())
                .associate { it.credentialId to it.changedAt }
            for ((id, index) in legacy) {
                val input = inputs[index]
                val changed = history[id]?.let(Instant::fromEpochMilliseconds) ?: input.createdAt
                inputs[index] = input.copy(passwordChangedAt = changed)
            }
        }
    }

    private val fallbackSessionData = CredentialSessionData()
    private suspend fun sessionData() = currentCoroutineContext()[CredentialSessionData] ?: fallbackSessionData

    private suspend fun loadTotpInputs(vek: ByteArray, inputs: MutableList<CredentialTotpInput>) {
        val data = sessionData()
        val enrolled = data.enrolledIds
        if (enrolled == null) {
            var after: String? = null
            do {
                val page = credentialDao.loginPage(after, TOTP_PAGE_SIZE)
                page.forEach { decryptTotpDisplayInput(it, vek)?.let(inputs::add) }
                page.lastOrNull()?.let { after = it.id }
            } while (page.size == TOTP_PAGE_SIZE)
            if (data !== fallbackSessionData) data.enrolledIds = inputs.map { it.id.value }
        } else {
            enrolled.chunked(TAG_LOOKUP_BATCH_SIZE).forEach { ids ->
                credentialDao.enrolledLogins(ids).forEach { decryptTotpDisplayInput(it, vek)?.let(inputs::add) }
            }
        }
    }

    // The domain write API carries no scan token. The health screen reads and writes in
    // the same job. A detached caller can write only while its possible snapshots still agree.
    private var firstScanSession: Any? = null
    private val scans = MutableStateFlow(emptyMap<Job, HealthScan>())

    private suspend fun rememberScan(owner: Job?, entities: List<CredentialRecordEntity>) {
        val data = sessionData()
        val scan = HealthScan(data.identity, entities.associate { it.id to (data.version(it.id) to it.updatedAt) })
        if (firstScanSession == null) firstScanSession = data.identity
        if (firstScanSession === data.identity) {
            scan.versions.forEach { (id, version) -> data.detachedVersions.getOrPut(id) { version } }
        }
        if (owner == null) return
        val previous = scans.getAndUpdate { it + (owner to scan) }
        if (owner !in previous) owner.invokeOnCompletion { scans.update { it - owner } }
    }

    private class HealthScan(val session: Any, val versions: Map<String, Pair<Long, Long>>)

    override suspend fun updateHealth(id: CredentialId, health: PasswordHealth): Result<Unit> {
        val scan = scans.value[currentCoroutineContext()[Job]]
        return repositoryResult {
            sessionManager.withUnlockedSession { vek ->
                id.value.requireRecordIdentifier("Credential ID")
                validatePasswordHealth(health)
                val entity = credentialDao.getById(id.value) ?: run {
                    if (firstScanSession != null) return@withUnlockedSession
                    error("Credential not found")
                }
                if (entity.type == "pv6:item") return@withUnlockedSession
                val data = sessionData()
                val version = data.version(id.value) to entity.updatedAt
                val current = when {
                    scan != null -> scan.session === data.identity && scan.versions[id.value] == version
                    firstScanSession == null -> true
                    else -> firstScanSession === data.identity && data.detachedVersions[id.value] == version
                }
                if (current) {
                    data.invalidate(id.value)
                    updateEncryptedHealth(entity, health, vek)
                }
            }
        }
    }

    // ==================== Helper Functions ====================

    private suspend fun deriveRecordKey(vek: ByteArray, context: String): ByteArray {
        return cryptoEngine.deriveSubkey(vek, context, 32).getOrThrow()
    }

    private suspend fun updateEncryptedHealth(
        entity: CredentialRecordEntity,
        health: PasswordHealth,
        vek: ByteArray,
    ) {
        val recordKey = deriveRecordKey(vek, "record:${entity.id}")
        var summaryJson: ByteArray? = null
        var updatedJson: ByteArray? = null
        var encryptedSummary: EncryptedData? = null
        try {
            summaryJson = decryptPayload(
                ciphertext = entity.summaryPayload,
                nonce = entity.summaryNonce,
                key = recordKey,
                associatedData = credentialAssociatedData(entity.id, "summary"),
            )
            val summary = json.decodeFromString<SummaryPayload>(summaryJson.decodeUtf8Strict())
            validateSummaryPayload(summary)
            verifyEntityRouting(summary, entity)
            updatedJson = json.encodeToString(
                summary.copy(passwordHealth = health.toSerialized()),
            ).encodeToByteArray()
            val encrypted = PaddedPayload.encrypt(
                cryptoEngine = cryptoEngine,
                plaintext = updatedJson,
                key = recordKey,
                associatedData = credentialAssociatedData(entity.id, "summary"),
                maxPlaintextBytes = MAX_CREDENTIAL_PLAINTEXT_BYTES,
            ).getOrThrow()
            encryptedSummary = encrypted
            credentialDao.updateEncryptedSummary(
                id = entity.id,
                summaryPayload = CryptoEnvelope.encode(encrypted),
                summaryNonce = encrypted.nonce.copyOf(),
                expectedNonce = entity.summaryNonce,
            )
        } finally {
            summaryJson?.let { cryptoEngine.secureWipe(it) }
            updatedJson?.let { cryptoEngine.secureWipe(it) }
            encryptedSummary?.clear()
            cryptoEngine.secureWipe(recordKey)
        }
    }

    private suspend fun prepareCredentialSave(
        credential: Credential,
        vek: ByteArray,
        now: Instant,
    ): CredentialSavePlan {
        validateCredential(credential)
        validateCredentialRelations(credential)
        val previousEntity = credentialDao.getById(credential.id.value)
        require(previousEntity?.type != "pv6:item")
        // save() also creates explicit IDs with caller-supplied timestamps. Only a previously
        // observed ID proves that the missing row belonged to an existing editor in this session.
        check(previousEntity != null || !sessionData().wasObserved(credential.id.value)) {
            "Credential no longer exists"
        }
        var previousPasswordState: PersistedPasswordState? = null
        try {
            previousPasswordState = previousEntity?.let { decryptPasswordState(it, vek) }
            val previousPassword = previousPasswordState?.password
            val passwordChanged = previousEntity != null && previousPassword != credential.password
            val passwordChangedAt = resolvePasswordChangedAt(
                credential = credential,
                previousEntity = previousEntity,
                previousState = previousPasswordState,
                passwordChanged = passwordChanged,
                now = now,
            )
            val credentialToPersist = credential.copy(
                createdAt = previousEntity
                    ?.let { Instant.fromEpochMilliseconds(it.createdAt) }
                    ?: credential.createdAt,
                passwordHealth = if (passwordChanged) PasswordHealth.UNKNOWN else credential.passwordHealth,
            )
            return CredentialSavePlan(
                credential = credentialToPersist,
                isUpdate = previousEntity != null,
                passwordChangedAtEpochMillis = passwordChangedAt,
                previousPasswordForHistory = if (passwordChanged) previousPassword else null,
            ).also {
                if (!passwordChanged) previousPassword?.clear()
                previousPasswordState = null
            }
        } finally {
            previousPasswordState?.password?.clear()
        }
    }

    private suspend fun validateCredentialRelations(credential: Credential) {
        credential.folderId?.let { folderId ->
            require(folderDao.exists(folderId.value)) { "Credential folder does not exist" }
        }
        require(credential.tagIds.all { tagId -> tagDao.exists(tagId.value) }) {
            "Credential tag does not exist"
        }
    }

    private suspend fun resolvePasswordChangedAt(
        credential: Credential,
        previousEntity: CredentialRecordEntity?,
        previousState: PersistedPasswordState?,
        passwordChanged: Boolean,
        now: Instant,
    ): Long? = when {
        credential.password?.isNotEmpty() != true -> null
        previousEntity == null || passwordChanged -> now.toEpochMilliseconds()
        else -> previousState?.changedAtEpochMillis
            ?: passwordHistoryDao.getLatestByCredential(credential.id.value)?.changedAt
            ?: previousEntity.createdAt
    }

    private fun validateCredential(credential: Credential) {
        credential.id.value.requireRecordIdentifier("Credential ID")
        credential.folderId?.value?.requireRecordIdentifier("Folder ID")
        credential.tagIds.forEach { it.value.requireRecordIdentifier("Tag ID") }
        require(credential.tagIds.size <= MAX_TAG_COUNT)
        require(
            credential.title.isNotBlank() &&
                credential.title.hasAtMostCodePoints(MAX_TITLE_LENGTH) &&
                credential.title.hasOnlySafeTextCodePoints(),
        )
        require(credential.urls.size <= MAX_URL_COUNT)
        require(credential.recoveryCodes.size <= MAX_SECRET_LIST_COUNT)
        require(credential.apiKeys.size <= MAX_SECRET_LIST_COUNT)
        require(credential.licenseKeys.size <= MAX_SECRET_LIST_COUNT)
        require(credential.customFields.size <= MAX_CUSTOM_FIELD_COUNT)
        require(credential.username.hasValidSingleLineEncodingAndLength(MAX_SENSITIVE_LENGTH))
        require(credential.email.hasValidSingleLineEncodingAndLength(MAX_SENSITIVE_LENGTH))
        require(credential.password.hasValidEncodingAndLength(MAX_SENSITIVE_LENGTH))
        require(credential.notes.hasValidEncodingAndLength(MAX_NOTES_LENGTH))
        require(credential.recoveryCodes.all { it.hasValidEncodingAndLength(MAX_SENSITIVE_LENGTH) })
        require(credential.apiKeys.all { it.hasValidEncodingAndLength(MAX_SENSITIVE_LENGTH) })
        require(credential.licenseKeys.all { it.hasValidEncodingAndLength(MAX_SENSITIVE_LENGTH) })
        val customFieldIds = credential.customFields.map { field ->
            field.id.value.requireRecordIdentifier("Custom field ID")
            require(
                field.name.isNotBlank() &&
                    field.name.hasAtMostCodePoints(MAX_CUSTOM_FIELD_NAME_LENGTH) &&
                    field.name.hasOnlySafeTextCodePoints() &&
                    field.value.hasValidEncodingAndLength(MAX_CUSTOM_FIELD_VALUE_LENGTH),
            )
            field.id.value
        }
        require(customFieldIds.size == customFieldIds.toSet().size) {
            "Custom field IDs must be unique"
        }
        require(credential.urls.all { it.value.hasAtMostCodePoints(MAX_URL_LENGTH) && it.host() != null })
        validatePasswordHealth(credential.passwordHealth)
        (credential.type as? CredentialType.Custom)?.id?.requireRecordIdentifier("Custom credential type ID")
        credential.totp?.let { totp ->
            require(credential.type == CredentialType.Login)
            require(totp.secret.toStringUnsafe().isValidTotpSecret())
            require(totp.issuer.isValidTotpLabel())
            require(totp.accountName.isValidTotpLabel())
            require(totp.digits in SUPPORTED_TOTP_DIGITS)
            require(totp.periodSeconds in MIN_TOTP_PERIOD_SECONDS..MAX_TOTP_PERIOD_SECONDS)
        }
    }

    internal suspend fun encryptCredential(
        credential: Credential,
        vek: ByteArray,
        now: Instant,
        passwordChangedAtEpochMillis: Long?,
        storageType: String = credential.type.toSerializedString(),
    ): CredentialRecordEntity {
        val recordKey = deriveRecordKey(vek, "record:${credential.id.value}")
        var summaryJson: ByteArray? = null
        var secretJson: ByteArray? = null
        var encryptedSummary: EncryptedData? = null
        var encryptedSecret: EncryptedData? = null
        try {
            val routing = Routing(
                credentialDao.healthVaultId(), storageType, credential.folderId?.value, credential.isFavorite,
                credential.createdAt.toEpochMilliseconds(), now.toEpochMilliseconds(),
                credential.lastUsedAt?.toEpochMilliseconds(),
            )
            summaryJson = json.encodeToString(credential.toSummaryPayload().copy(routing = routing)).encodeToByteArray()
            require(summaryJson.size <= MAX_CREDENTIAL_PLAINTEXT_BYTES)
            val summary = PaddedPayload.encrypt(
                cryptoEngine = cryptoEngine,
                plaintext = summaryJson,
                key = recordKey,
                associatedData = credentialAssociatedData(credential.id.value, "summary"),
                maxPlaintextBytes = MAX_CREDENTIAL_PLAINTEXT_BYTES,
            ).getOrThrow()
            encryptedSummary = summary

            secretJson = json.encodeToString(
                credential.toSecretPayload(passwordChangedAtEpochMillis),
            ).encodeToByteArray()
            require(secretJson.size <= MAX_CREDENTIAL_PLAINTEXT_BYTES)
            val secret = PaddedPayload.encrypt(
                cryptoEngine = cryptoEngine,
                plaintext = secretJson,
                key = recordKey,
                associatedData = credentialAssociatedData(credential.id.value, "secret"),
                maxPlaintextBytes = MAX_CREDENTIAL_PLAINTEXT_BYTES,
            ).getOrThrow()
            encryptedSecret = secret

            return credential.toRecordEntity(
                encryptedSummary = summary,
                encryptedSecret = secret,
                updatedAt = now,
            ).copy(type = storageType)
        } finally {
            summaryJson?.let { cryptoEngine.secureWipe(it) }
            secretJson?.let { cryptoEngine.secureWipe(it) }
            encryptedSummary?.clear()
            encryptedSecret?.clear()
            cryptoEngine.secureWipe(recordKey)
        }
    }

    private fun Credential.toSummaryPayload(): SummaryPayload = SummaryPayload(
        title = title,
        // The encrypted summary retains list/search usability without adding a
        // plaintext username/email column or public index.
        usernameHint = username?.toStringUnsafe(),
        emailHint = email?.toStringUnsafe(),
        passwordHealth = passwordHealth.toSerialized(),
        expiresAtEpochMillis = expiresAt?.toEpochMilliseconds(),
    )

    private fun Credential.toSecretPayload(passwordChangedAtEpochMillis: Long?): SecretPayload = SecretPayload(
        username = username?.toStringUnsafe(),
        email = email?.toStringUnsafe(),
        password = password?.toStringUnsafe(),
        urls = urls.map { it.value },
        notes = notes?.toStringUnsafe(),
        recoveryCodes = recoveryCodes.map { it.toStringUnsafe() },
        apiKeys = apiKeys.map { it.toStringUnsafe() },
        licenseKeys = licenseKeys.map { it.toStringUnsafe() },
        customFields = customFields.map { field ->
            SerializedCustomField(
                id = field.id.value,
                name = field.name,
                value = field.value.toStringUnsafe(),
                isSecret = field.isSecret,
            )
        },
        totp = totp?.let { configuration ->
            SerializedTotp(
                secret = configuration.secret.toStringUnsafe(),
                issuer = configuration.issuer,
                accountName = configuration.accountName,
                algorithm = configuration.algorithm.name,
                digits = configuration.digits,
                periodSeconds = configuration.periodSeconds,
            )
        },
        passwordChangedAtEpochMillis = passwordChangedAtEpochMillis,
    )

    private fun Credential.toRecordEntity(
        encryptedSummary: EncryptedData,
        encryptedSecret: EncryptedData,
        updatedAt: Instant,
    ): CredentialRecordEntity = CredentialRecordEntity(
        id = id.value,
        type = type.toSerializedString(),
        summaryPayload = CryptoEnvelope.encode(encryptedSummary),
        summaryNonce = encryptedSummary.nonce.copyOf(),
        secretPayload = CryptoEnvelope.encode(encryptedSecret),
        secretNonce = encryptedSecret.nonce.copyOf(),
        folderId = folderId?.value,
        isFavorite = isFavorite,
        createdAt = createdAt.toEpochMilliseconds(),
        updatedAt = updatedAt.toEpochMilliseconds(),
        lastUsedAt = lastUsedAt?.toEpochMilliseconds(),
    )

    @Suppress("TooGenericExceptionCaught") // Cleanup applies to crypto, decoding, and validation failures alike.
    internal suspend fun decryptCredential(
        entity: CredentialRecordEntity,
        vek: ByteArray,
    ): Credential {
        entity.id.requireRecordIdentifier("Credential ID")
        entity.folderId?.requireRecordIdentifier("Folder ID")
        val recordKey = deriveRecordKey(vek, "record:${entity.id}")
        var summaryJson: ByteArray? = null
        var secretJson: ByteArray? = null
        var history = emptyList<PasswordHistoryEntry>()
        var totp: TotpConfiguration? = null
        var credential: Credential? = null
        try {
            summaryJson = decryptPayload(
                ciphertext = entity.summaryPayload,
                nonce = entity.summaryNonce,
                key = recordKey,
                associatedData = credentialAssociatedData(entity.id, "summary"),
            )
            val summary = json.decodeFromString<SummaryPayload>(summaryJson.decodeUtf8Strict())
            validateSummaryPayload(summary)
            verifyEntityRouting(summary, entity)

            secretJson = decryptPayload(
                ciphertext = entity.secretPayload,
                nonce = entity.secretNonce,
                key = recordKey,
                associatedData = credentialAssociatedData(entity.id, "secret"),
            )
            val secret = json.decodeFromString<SecretPayload>(secretJson.decodeUtf8Strict())
            validateSummarySecretConsistency(summary, secret.username, secret.email)
            validateSecretPayload(secret)
            val relations = decryptCredentialRelations(entity, vek)
            history = relations.passwordHistory
            totp = secret.totp?.toDomain()

            credential = buildCredential(entity, summary, secret, relations, totp)
            validateCredential(credential)
            return requireNotNull(credential)
        } catch (error: Exception) {
            credential?.clearSensitiveValues() ?: run {
                history.forEach { it.password.clear() }
                totp?.clear()
            }
            throw error
        } finally {
            summaryJson?.let { cryptoEngine.secureWipe(it) }
            secretJson?.let { cryptoEngine.secureWipe(it) }
            cryptoEngine.secureWipe(recordKey)
        }
    }

    private suspend fun decryptCredentialRelations(
        entity: CredentialRecordEntity,
        vek: ByteArray,
    ): CredentialRelations {
        val tagIds = credentialDao
            .getTagCrossRefsForCredential(entity.id)
            .mapTo(mutableSetOf()) { reference ->
                reference.tagId.requireRecordIdentifier("Tag ID")
                TagId(reference.tagId)
            }
        require(tagIds.size <= MAX_TAG_COUNT)
        val attachments = attachmentDao
            .getByCredential(entity.id)
            .map { attachmentToDomainModel(it, entity.id, vek) }
        return CredentialRelations(
            tagIds = tagIds,
            attachments = attachments,
            passwordHistory = decryptPasswordHistory(entity.id, vek),
        )
    }

    private fun buildCredential(
        entity: CredentialRecordEntity,
        summary: SummaryPayload,
        secret: SecretPayload,
        relations: CredentialRelations,
        totp: TotpConfiguration?,
    ): Credential = Credential(
        id = CredentialId(entity.id),
        type = entity.type.toCredentialType(),
        title = summary.title,
        username = secret.username?.let(SensitiveText::from),
        email = secret.email?.let(SensitiveText::from),
        password = secret.password?.let(SensitiveText::from),
        urls = secret.urls.map(::UrlValue),
        notes = secret.notes?.let(SensitiveText::from),
        recoveryCodes = secret.recoveryCodes.map(SensitiveText::from),
        apiKeys = secret.apiKeys.map(SensitiveText::from),
        licenseKeys = secret.licenseKeys.map(SensitiveText::from),
        customFields = secret.customFields.map { field ->
            CustomField(
                id = CustomFieldId(field.id),
                name = field.name,
                value = SensitiveText.from(field.value),
                isSecret = field.isSecret,
            )
        },
        folderId = entity.folderId?.let(::FolderId),
        tagIds = relations.tagIds,
        isFavorite = entity.isFavorite,
        attachments = relations.attachments,
        passwordHistory = relations.passwordHistory,
        createdAt = Instant.fromEpochMilliseconds(entity.createdAt),
        updatedAt = Instant.fromEpochMilliseconds(entity.updatedAt),
        lastUsedAt = entity.lastUsedAt?.let(Instant::fromEpochMilliseconds),
        passwordHealth = summary.passwordHealth.toDomain(),
        totp = totp,
        expiresAt = summary.expiresAtEpochMillis?.let(Instant::fromEpochMilliseconds),
    )

    private suspend fun decryptPasswordState(
        entity: CredentialRecordEntity,
        vek: ByteArray,
    ): PersistedPasswordState {
        val recordKey = deriveRecordKey(vek, "record:${entity.id}")
        var secretJson: ByteArray? = null
        return try {
            secretJson = decryptPayload(
                ciphertext = entity.secretPayload,
                nonce = entity.secretNonce,
                key = recordKey,
                associatedData = credentialAssociatedData(entity.id, "secret")
            )
            val secret = json.decodeFromString<PasswordStatePayload>(secretJson.decodeUtf8Strict())
            require(secret.password.hasValidEncodingAndLength(MAX_SENSITIVE_LENGTH))
            PersistedPasswordState(
                password = secret.password?.let(SensitiveText::from),
                changedAtEpochMillis = secret.passwordChangedAtEpochMillis,
            )
        } finally {
            cryptoEngine.secureWipe(recordKey)
            secretJson?.let { cryptoEngine.secureWipe(it) }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Clear every decoded secret regardless of the failing boundary.
    private suspend fun decryptHealthInput(
        entity: CredentialRecordEntity,
        vek: ByteArray,
        tagIds: Set<TagId>,
    ): CredentialHealthInput {
        entity.id.requireRecordIdentifier("Credential ID")
        entity.folderId?.requireRecordIdentifier("Folder ID")
        val recordKey = deriveRecordKey(vek, "record:${entity.id}")
        var summaryJson: ByteArray? = null
        var secretJson: ByteArray? = null
        var username: SensitiveText? = null
        var email: SensitiveText? = null
        var password: SensitiveText? = null
        try {
            summaryJson = decryptPayload(
                ciphertext = entity.summaryPayload,
                nonce = entity.summaryNonce,
                key = recordKey,
                associatedData = credentialAssociatedData(entity.id, "summary"),
            )
            val summary = json.decodeFromString<SummaryPayload>(summaryJson.decodeUtf8Strict())
            validateSummaryPayload(summary)
            verifyEntityRouting(summary, entity)
            secretJson = decryptPayload(
                ciphertext = entity.secretPayload,
                nonce = entity.secretNonce,
                key = recordKey,
                associatedData = credentialAssociatedData(entity.id, "secret"),
            )
            val secret = json.decodeFromString<HealthSecretPayload>(secretJson.decodeUtf8Strict())
            validateSummarySecretConsistency(summary, secret.username, secret.email)
            val passwordChangedAt = if (secret.password.isNullOrEmpty()) null else
                secret.passwordChangedAtEpochMillis

            username = secret.username?.let(SensitiveText::from)
            email = secret.email?.let(SensitiveText::from)
            password = secret.password?.let(SensitiveText::from)
            return buildHealthInput(
                entity = entity,
                summary = summary,
                username = username,
                email = email,
                password = password,
                tagIds = tagIds,
                passwordChangedAtEpochMillis = passwordChangedAt,
            ).copy(
                insecureHttp = secret.urls.any(::isInsecureHttp),
                expiresAt = summary.expiresAtEpochMillis?.let(Instant::fromEpochMilliseconds),
                hasStoredTotp = secret.totp != null,
                sensitiveAccountWithoutTwoFactor = isSensitiveAccountWithHosts(
                    CredentialId(entity.id), secret.urls.mapNotNullTo(mutableSetOf(), ::healthUrlHost),
                ) && secret.totp == null,
            ).also(::validateHealthInput)
        } catch (error: Exception) {
            username?.clear()
            email?.clear()
            password?.clear()
            throw error
        } finally {
            summaryJson?.let { cryptoEngine.secureWipe(it) }
            secretJson?.let { cryptoEngine.secureWipe(it) }
            cryptoEngine.secureWipe(recordKey)
        }
    }

    @Suppress("TooGenericExceptionCaught") // A partially decoded seed must be cleared on every failure path.
    private suspend fun decryptTotpDisplayInput(
        entity: CredentialRecordEntity,
        vek: ByteArray,
    ): CredentialTotpInput? {
        entity.id.requireRecordIdentifier("Credential ID")
        require(entity.type.toCredentialType() == CredentialType.Login)
        val recordKey = deriveRecordKey(vek, "record:${entity.id}")
        var summaryJson: ByteArray? = null
        var secretJson: ByteArray? = null
        var configuration: TotpConfiguration? = null
        try {
            summaryJson = decryptPayload(
                ciphertext = entity.summaryPayload,
                nonce = entity.summaryNonce,
                key = recordKey,
                associatedData = credentialAssociatedData(entity.id, "summary"),
            )
            val summary = json.decodeFromString<SummaryPayload>(summaryJson.decodeUtf8Strict())
            validateSummaryPayload(summary)
            verifyEntityRouting(summary, entity)
            secretJson = decryptPayload(
                ciphertext = entity.secretPayload,
                nonce = entity.secretNonce,
                key = recordKey,
                associatedData = credentialAssociatedData(entity.id, "secret"),
            )
            val secret = json.decodeFromString<TotpDisplaySecretPayload>(secretJson.decodeUtf8Strict())
            validateSummarySecretConsistency(summary, secret.username, secret.email)
            configuration = secret.totp?.toDomain() ?: return null
            return CredentialTotpInput(
                id = CredentialId(entity.id),
                title = summary.title,
                displayUsername = summary.usernameHint ?: summary.emailHint,
                configuration = configuration,
            )
        } catch (error: Exception) {
            configuration?.clear()
            throw error
        } finally {
            summaryJson?.let { cryptoEngine.secureWipe(it) }
            secretJson?.let { cryptoEngine.secureWipe(it) }
            cryptoEngine.secureWipe(recordKey)
        }
    }

    private fun buildHealthInput(
        entity: CredentialRecordEntity,
        summary: SummaryPayload,
        username: SensitiveText?,
        email: SensitiveText?,
        password: SensitiveText?,
        tagIds: Set<TagId>,
        passwordChangedAtEpochMillis: Long?,
    ): CredentialHealthInput = CredentialHealthInput(
        id = CredentialId(entity.id),
        type = entity.type.toCredentialType(),
        title = summary.title,
        username = username,
        email = email,
        password = password,
        isFavorite = entity.isFavorite,
        folderId = entity.folderId?.let(::FolderId),
        tagIds = tagIds,
        createdAt = Instant.fromEpochMilliseconds(entity.createdAt),
        updatedAt = Instant.fromEpochMilliseconds(entity.updatedAt),
        lastUsedAt = entity.lastUsedAt?.let(Instant::fromEpochMilliseconds),
        passwordHealth = summary.passwordHealth.toDomain(),
        passwordChangedAt = passwordChangedAtEpochMillis?.let(Instant::fromEpochMilliseconds),
    )

    private fun validateHealthInput(input: CredentialHealthInput) {
        input.id.value.requireRecordIdentifier("Credential ID")
        input.folderId?.value?.requireRecordIdentifier("Folder ID")
        input.tagIds.forEach { it.value.requireRecordIdentifier("Tag ID") }
        require(
            input.title.isNotBlank() &&
                input.title.hasAtMostCodePoints(MAX_TITLE_LENGTH) &&
                input.title.hasOnlySafeTextCodePoints(),
        )
        require(input.username.hasValidSingleLineEncodingAndLength(MAX_SENSITIVE_LENGTH))
        require(input.email.hasValidSingleLineEncodingAndLength(MAX_SENSITIVE_LENGTH))
        require(input.password.hasValidEncodingAndLength(MAX_SENSITIVE_LENGTH))
        (input.type as? CredentialType.Custom)?.id?.requireRecordIdentifier("Custom credential type ID")
    }

    internal suspend fun decryptSummary(
        projection: CredentialSummaryProjection,
        vek: ByteArray,
        tagIds: Set<TagId>,
        vault: String? = null,
    ): CredentialSummary.Decrypted {
        projection.id.requireRecordIdentifier("Credential ID")
        projection.folderId?.requireRecordIdentifier("Folder ID")
        tagIds.forEach { it.value.requireRecordIdentifier("Tag ID") }
        require(tagIds.size <= MAX_TAG_COUNT)
        val recordKey = deriveRecordKey(vek, "record:${projection.id}")
        var summaryJson: ByteArray? = null
        return try {
            summaryJson = decryptPayload(
                ciphertext = projection.summaryPayload,
                nonce = projection.summaryNonce,
                key = recordKey,
                associatedData = credentialAssociatedData(projection.id, "summary"),
            )
            val summary = json.decodeFromString<SummaryPayload>(summaryJson.decodeUtf8Strict())
            validateSummaryPayload(summary)
            if (summary.routing != null) {
                verifyRouting(
                    summary.routing,
                    Routing(
                        vault ?: credentialDao.healthVaultId(), projection.type, projection.folderId,
                        projection.isFavorite, projection.createdAt, projection.updatedAt, projection.lastUsedAt,
                    ),
                )
            }

            CredentialSummary.Decrypted(
                id = CredentialId(projection.id),
                type = projection.type.toCredentialType(),
                title = summary.title,
                displayUsername = summary.usernameHint ?: summary.emailHint,
                expiresAt = summary.expiresAtEpochMillis?.let(Instant::fromEpochMilliseconds),
                isFavorite = projection.isFavorite,
                folderId = projection.folderId?.let(::FolderId),
                tagIds = tagIds,
                passwordHealth = summary.passwordHealth.toDomain(),
                lastUsedAt = projection.lastUsedAt?.let(Instant::fromEpochMilliseconds),
                createdAt = Instant.fromEpochMilliseconds(projection.createdAt),
                updatedAt = Instant.fromEpochMilliseconds(projection.updatedAt),
            )
        } finally {
            summaryJson?.let { cryptoEngine.secureWipe(it) }
            cryptoEngine.secureWipe(recordKey)
        }
    }

    internal suspend fun listAttachmentsUnlocked(
        id: CredentialId,
        vek: ByteArray,
    ): List<AttachmentMetadata> = attachmentDao.getByCredential(id.value).map { entity ->
        attachmentToDomainModel(entity, id.value, vek)
    }

    private suspend fun attachmentToDomainModel(
        entity: AttachmentRecordEntity,
        expectedCredentialId: String,
        vek: ByteArray,
    ): AttachmentMetadata {
        entity.id.requireRecordIdentifier("Attachment ID")
        entity.credentialId.requireRecordIdentifier("Credential ID")
        require(entity.credentialId == expectedCredentialId)
        entity.keyDerivationContext.requireRecordIdentifier("Attachment key context")
        require(entity.mimeType.isNotBlank() && entity.mimeType.hasAtMostCodePoints(MAX_ATTACHMENT_MIME_TYPE_LENGTH))
        require(entity.mimeType.hasOnlySafeTextCodePoints())
        require(entity.sizeBytes in 0..MAX_ATTACHMENT_SIZE_BYTES)
        val storageKind = entity.requireStableStorageKind()
        if (storageKind == AttachmentStorageKind.MANAGED) {
            require(entity.sizeBytes <= AttachmentPolicy.MAX_FILE_SIZE_BYTES)
            require(entity.storagePath.isManagedAttachmentObjectPath())
        }
        val filename = readAttachmentFilename(entity, expectedCredentialId, vek, cryptoEngine)
        return AttachmentMetadata(
            id = AttachmentId(entity.id),
            fileName = filename.collisionName,
            mimeType = entity.mimeType,
            sizeBytes = entity.sizeBytes,
            createdAt = Instant.fromEpochMilliseconds(entity.createdAt),
            availability = when (filename) {
                is AttachmentFilenameRead.Corrupted -> AttachmentAvailability.CORRUPTED_FILENAME
                is AttachmentFilenameRead.Readable -> when {
                    filename.requiresRename -> AttachmentAvailability.FILENAME_REQUIRES_RENAME
                    storageKind == AttachmentStorageKind.MANAGED -> AttachmentAvailability.AVAILABLE
                    else -> AttachmentAvailability.LEGACY_METADATA_ONLY
                }
            },
        )
    }

    private fun PasswordHealth.toSerialized() = SerializedPasswordHealth(
        score = score.name,
        isDuplicate = isDuplicate,
        isWeak = isWeak,
        isOld = isOld,
        ageDays = ageDays,
    )

    private fun validatePasswordHealth(health: PasswordHealth) {
        val ageDays = health.ageDays
        require(ageDays == null || ageDays >= 0)
    }

    private fun SerializedPasswordHealth.toDomain() = PasswordHealth(
        score = runCatching { PasswordScore.valueOf(score) }.getOrDefault(PasswordScore.UNKNOWN),
        isDuplicate = isDuplicate,
        isWeak = isWeak,
        isOld = isOld,
        ageDays = ageDays,
    ).also { health ->
        validatePasswordHealth(health)
    }

    private fun validateSummaryPayload(summary: SummaryPayload) {
        require(
            summary.title.isNotBlank() &&
                summary.title.hasAtMostCodePoints(MAX_TITLE_LENGTH) &&
                summary.title.hasOnlySafeTextCodePoints(),
        )
        require(summary.usernameHint.hasValidSingleLineEncodingAndLength(MAX_SENSITIVE_LENGTH))
        require(summary.emailHint.hasValidSingleLineEncodingAndLength(MAX_SENSITIVE_LENGTH))
        summary.passwordHealth.toDomain()
    }

    private fun validateSummarySecretConsistency(
        summary: SummaryPayload,
        username: String?,
        email: String?,
    ) {
        require(summary.usernameHint == username)
        require(summary.emailHint == email)
    }

    private fun validateSecretPayload(secret: SecretPayload) {
        require(secret.username.hasValidSingleLineEncodingAndLength(MAX_SENSITIVE_LENGTH))
        require(secret.email.hasValidSingleLineEncodingAndLength(MAX_SENSITIVE_LENGTH))
        require(secret.password.hasValidEncodingAndLength(MAX_SENSITIVE_LENGTH))
        require(secret.notes.hasValidEncodingAndLength(MAX_NOTES_LENGTH))
        require(secret.urls.size <= MAX_URL_COUNT)
        require(
            secret.urls.all { value ->
                value.hasAtMostCodePoints(MAX_URL_LENGTH) && UrlValue(value).host() != null
            },
        )
        require(secret.recoveryCodes.isValidSensitiveList())
        require(secret.apiKeys.isValidSensitiveList())
        require(secret.licenseKeys.isValidSensitiveList())
        validateSerializedCustomFields(secret.customFields)
        require(secret.password?.isNotEmpty() == true || secret.passwordChangedAtEpochMillis == null)
    }

    private fun List<String>.isValidSensitiveList(): Boolean =
        size <= MAX_SECRET_LIST_COUNT && all { it.hasValidEncodingAndLength(MAX_SENSITIVE_LENGTH) }

    private fun validateSerializedCustomFields(fields: List<SerializedCustomField>) {
        require(fields.size <= MAX_CUSTOM_FIELD_COUNT)
        val ids = fields.map { field ->
            field.id.requireRecordIdentifier("Custom field ID")
            require(
                field.name.isNotBlank() &&
                    field.name.hasAtMostCodePoints(MAX_CUSTOM_FIELD_NAME_LENGTH) &&
                    field.name.hasOnlySafeTextCodePoints() &&
                    field.value.hasValidEncodingAndLength(MAX_CUSTOM_FIELD_VALUE_LENGTH),
            )
            field.id
        }
        require(ids.size == ids.toSet().size) { "Custom field IDs must be unique" }
    }

    @Suppress("TooGenericExceptionCaught") // Invalid decoded configurations must clear their copied secret.
    private fun SerializedTotp.toDomain(): TotpConfiguration {
        val parsedAlgorithm = runCatching { TotpAlgorithm.valueOf(algorithm) }
            .getOrElse { throw IllegalArgumentException("Invalid TOTP configuration") }
        val configuration = TotpConfiguration(
            secret = SensitiveText.from(secret),
            issuer = issuer,
            accountName = accountName,
            algorithm = parsedAlgorithm,
            digits = digits,
            periodSeconds = periodSeconds,
        )
        return try {
            require(configuration.secret.toStringUnsafe().isValidTotpSecret())
            require(configuration.issuer.isValidTotpLabel())
            require(configuration.accountName.isValidTotpLabel())
            require(configuration.digits in SUPPORTED_TOTP_DIGITS)
            require(configuration.periodSeconds in MIN_TOTP_PERIOD_SECONDS..MAX_TOTP_PERIOD_SECONDS)
            configuration
        } catch (error: Exception) {
            configuration.clear()
            throw error
        }
    }

    private fun String?.isValidTotpLabel(): Boolean =
        this == null || (
            isNotBlank() &&
                hasAtMostCodePoints(MAX_TOTP_LABEL_LENGTH) &&
                hasOnlySafeTextCodePoints()
        )

    private fun String.isValidTotpSecret(): Boolean {
        val hasValidEncodingShape =
            length in MIN_TOTP_SECRET_LENGTH..MAX_TOTP_SECRET_LENGTH &&
                all { it in BASE32_ALPHABET } &&
                length % BASE32_BLOCK_CHARACTERS in VALID_BASE32_REMAINDERS
        if (!hasValidEncodingShape) return false

        val decodedByteCount = length * BASE32_BITS_PER_CHARACTER / BITS_PER_BYTE
        val unusedBitCount = length * BASE32_BITS_PER_CHARACTER % BITS_PER_BYTE
        val lastValue = BASE32_ALPHABET.indexOf(last())
        val hasCanonicalTrailingBits = unusedBitCount == 0 ||
            lastValue and ((1 shl unusedBitCount) - 1) == 0
        return decodedByteCount in MIN_TOTP_SECRET_BYTES..MAX_TOTP_SECRET_BYTES &&
            hasCanonicalTrailingBits
    }

    private fun SensitiveText?.hasValidEncodingAndLength(maxLength: Int): Boolean =
        this == null || (length <= maxLength && hasWellFormedUnicode())

    private fun SensitiveText?.hasValidSingleLineEncodingAndLength(maxLength: Int): Boolean =
        this == null || (
            length <= maxLength &&
                hasWellFormedUnicode() &&
                hasOnlySafeSingleLineCodePoints()
        )

    private fun String?.hasValidEncodingAndLength(maxLength: Int): Boolean =
        this == null || hasAtMostCodePoints(maxLength)

    private fun String?.hasValidSingleLineEncodingAndLength(maxLength: Int): Boolean =
        this == null || (hasAtMostCodePoints(maxLength) && hasOnlySafeTextCodePoints())

    private fun CredentialHealthInput.clearSensitiveValues() {
        username?.clear()
        email?.clear()
        password?.clear()
    }

    private suspend fun passwordHistoryToDomainModel(
        entity: PasswordHistoryRecordEntity,
        expectedCredentialId: String,
        vek: ByteArray,
    ): PasswordHistoryEntry {
        entity.id.requireRecordIdentifier("Password history ID")
        entity.credentialId.requireRecordIdentifier("Credential ID")
        require(entity.credentialId == expectedCredentialId)
        val historyKey = deriveRecordKey(vek, "history:${entity.id}")
        var passwordBytes: ByteArray? = null
        return try {
            passwordBytes = decryptPayload(
                ciphertext = entity.encryptedPassword,
                nonce = entity.passwordNonce,
                key = historyKey,
                associatedData = historyAssociatedData(entity.id, entity.credentialId),
            )
            require(passwordBytes.size <= MAX_SENSITIVE_UTF8_BYTES) {
                "Password history value exceeds the supported limit"
            }
            val password = passwordBytes.decodeUtf8Strict()
            require(password.hasValidEncodingAndLength(MAX_SENSITIVE_LENGTH)) {
                "Password history value exceeds the supported limit"
            }
            PasswordHistoryEntry(
                password = SensitiveText.from(password),
                changedAt = Instant.fromEpochMilliseconds(entity.changedAt),
            )
        } finally {
            passwordBytes?.let { cryptoEngine.secureWipe(it) }
            cryptoEngine.secureWipe(historyKey)
        }
    }

    @Suppress("TooGenericExceptionCaught") // Clear any history values decoded before a later row fails.
    private suspend fun decryptPasswordHistory(
        credentialId: String,
        vek: ByteArray,
    ): List<PasswordHistoryEntry> {
        val entities = passwordHistoryDao.getByCredential(credentialId)
        require(entities.size <= MAX_PASSWORD_HISTORY_COUNT) {
            "Password history exceeds the supported limit"
        }
        val history = mutableListOf<PasswordHistoryEntry>()
        try {
            entities.forEach { entity ->
                history += passwordHistoryToDomainModel(entity, credentialId, vek)
            }
            return history
        } catch (error: Exception) {
            history.forEach { it.password.clear() }
            throw error
        }
    }

    /**
     * Normalize the persisted envelope before decrypting.  No unauthenticated
     * retry with a different AAD is allowed: an authenticated record must be
     * bound to its immutable identity and purpose.
     */
    private suspend fun decryptPayload(
        ciphertext: ByteArray,
        nonce: ByteArray,
        key: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        require(ciphertext.size <= MAX_CREDENTIAL_ENCRYPTED_PAYLOAD_BYTES)
        return PaddedPayload.decrypt(
            cryptoEngine = cryptoEngine,
            storedCiphertext = ciphertext,
            nonce = nonce,
            key = key,
            associatedData = associatedData,
            maxPlaintextBytes = MAX_CREDENTIAL_PLAINTEXT_BYTES,
        ).getOrThrow()
    }

    private fun CredentialRecordEntity.routing(vault: String) =
        Routing(vault, type, folderId, isFavorite, createdAt, updatedAt, lastUsedAt)

    private suspend fun verifyEntityRouting(summary: SummaryPayload, entity: CredentialRecordEntity) {
        val routing = summary.routing ?: return
        verifyRouting(routing, entity.routing(credentialDao.healthVaultId()))
    }

    private suspend fun verifyRouting(authenticated: Routing?, indexed: Routing) {
        if (authenticated == null || authenticated == indexed) return
        // A legitimate SQLite FK cascade clears a deleted folder reference; no replacement is accepted.
        val former = authenticated.folder
        val removedFolder = former != null && indexed.folder == null &&
            authenticated.copy(folder = null) == indexed && !folderDao.exists(former)
        if (!removedFolder) throw CredentialRoutingIntegrityException()
    }

    private fun credentialAssociatedData(id: String, purpose: String): ByteArray =
        "passvault:credential:$id:$purpose:v1".encodeToByteArray()

    private fun historyAssociatedData(historyId: String, credentialId: String): ByteArray =
        "passvault:history:$historyId:$credentialId:v2".encodeToByteArray()

    private fun String.isManagedAttachmentObjectPath(): Boolean {
        val objectId = removePrefix("objects/").removeSuffix(".pva")
        return startsWith("objects/") &&
            endsWith(".pva") &&
            objectId.length == 36 &&
            objectId.indices.all { index ->
                if (index in UUID_HYPHEN_INDICES) {
                    objectId[index] == '-'
                } else {
                    objectId[index] in '0'..'9' || objectId[index] in 'a'..'f'
                }
            }
    }

    private companion object {
        const val TOTP_PAGE_SIZE = 100
        const val TAG_LOOKUP_BATCH_SIZE = 900
        const val MAX_ATTACHMENT_MIME_TYPE_LENGTH = 255
        const val MAX_ATTACHMENT_SIZE_BYTES = 4L * 1024L * 1024L * 1024L
        val UUID_HYPHEN_INDICES = setOf(8, 13, 18, 23)
        const val TOTP_VAULT_FORMAT_VERSION = 2
        // Mirrors core:otp's deliberate Google Authenticator compatibility
        // exception to RFC 4226 R6. Existing vaults must remain generatable.
        const val MIN_TOTP_SECRET_LENGTH = 16
        const val MAX_TOTP_SECRET_LENGTH = 205
        const val MIN_TOTP_SECRET_BYTES = 10
        const val MAX_TOTP_SECRET_BYTES = 128
        const val BASE32_BITS_PER_CHARACTER = 5
        const val BASE32_BLOCK_CHARACTERS = 8
        const val BITS_PER_BYTE = 8
        const val MAX_TOTP_LABEL_LENGTH = 200
        const val MIN_TOTP_PERIOD_SECONDS = 5
        const val MAX_TOTP_PERIOD_SECONDS = 300
        const val DEFAULT_TOTP_DIGITS = 6
        const val DEFAULT_TOTP_PERIOD_SECONDS = 30
        const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val SUPPORTED_TOTP_DIGITS = setOf(6, 8)
        val VALID_BASE32_REMAINDERS = setOf(0, 2, 4, 5, 7)
        const val MAX_TITLE_LENGTH = 200
        const val MAX_SENSITIVE_LENGTH = 4_096
        const val MAX_SENSITIVE_UTF8_BYTES = MAX_SENSITIVE_LENGTH * 4
        const val MAX_NOTES_LENGTH = 100_000
        const val MAX_URL_LENGTH = 2_048
        const val MAX_URL_COUNT = 100
        const val MAX_SECRET_LIST_COUNT = 100
        const val MAX_CUSTOM_FIELD_COUNT = 50
        const val MAX_CUSTOM_FIELD_NAME_LENGTH = 200
        const val MAX_CUSTOM_FIELD_VALUE_LENGTH = 20_000
        const val MAX_TAG_COUNT = 100
        const val MAX_PASSWORD_HISTORY_COUNT = 10
    }
}

// ==================== Extension Functions ====================

private fun CredentialType.toSerializedString(): String = when (this) {
    is CredentialType.Login -> "Login"
    is CredentialType.SecureNote -> "SecureNote"
    is CredentialType.ApiKey -> "ApiKey"
    is CredentialType.LicenseKey -> "LicenseKey"
    is CredentialType.RecoveryCodes -> "RecoveryCodes"
    is CredentialType.WiFiCredential -> "WiFiCredential"
    is CredentialType.Identity -> "Identity"
    is CredentialType.PaymentCard -> "PaymentCard"
    is CredentialType.Custom -> "Custom:$id"
}

private fun String.toCredentialType(): CredentialType = when {
    this == "Login" -> CredentialType.Login
    this == "SecureNote" -> CredentialType.SecureNote
    this == "ApiKey" -> CredentialType.ApiKey
    this == "LicenseKey" -> CredentialType.LicenseKey
    this == "RecoveryCodes" -> CredentialType.RecoveryCodes
    this == "WiFiCredential" -> CredentialType.WiFiCredential
    this == "Identity" -> CredentialType.Identity
    this == "PaymentCard" -> CredentialType.PaymentCard
    this.startsWith("Custom:") -> {
        val id = substringAfter(":")
        id.requireRecordIdentifier("Custom credential type ID")
        CredentialType.Custom(id)
    }
    else -> throw IllegalArgumentException("Unsupported credential type")
}

class CredentialRoutingIntegrityException internal constructor() :
    IllegalStateException("Credential routing metadata failed authentication")
