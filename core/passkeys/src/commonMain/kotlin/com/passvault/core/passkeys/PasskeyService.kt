package com.passvault.core.passkeys

import com.passvault.core.domain.provider.RevocationGenerationTracker

class PasskeyRecord(
    val id: ByteArray,
    val rpId: String,
    val user: ByteArray,
    val key: GeneratedKey,
    val discoverable: Boolean,
    val eligible: Boolean,
    val backedUp: Boolean = false,
) {
    init {
        require(rpId == CeremonyValidator.canonicalRp(rpId))
        require(id.size == 32 && user.size in 1..64)
        require(!eligible || key.privateKey.kind == PasskeyKeyKind.SOFTWARE)
        require(!backedUp || eligible)
    }
    override fun toString() = "PasskeyRecord([redacted])"

    internal fun clearSecrets() {
        user.fill(0)
        (key.privateKey as? SigningKey.Software)?.pkcs8?.fill(0)
    }
}

/** Vault-scoped storage. Insert checks generation, exclusions and uniqueness of IDs and public keys atomically. */
interface PasskeyStore {
    fun byRp(rpId: String): List<PasskeyRecord>
    fun insert(record: PasskeyRecord, exclude: List<ByteArray>, checkGeneration: () -> Unit)

    /** Atomically reserve a nonzero counter. Reject exhaustion and permit gaps after signing failures. */
    fun reserveHardwareCounter(record: PasskeyRecord): Long
}

class RegistrationOptions(
    val user: ByteArray,
    val algorithms: List<Algorithm>,
    val exclude: List<ByteArray> = emptyList(),
    val discoverable: Boolean = true,
    val backupEligible: Boolean = false,
)

class PasskeyCandidate(val id: ByteArray, val user: ByteArray, val algorithm: Algorithm)

class Registration(val id: ByteArray, val attestationObject: ByteArray, val clientDataJSON: ByteArray?)
class Assertion(
    val id: ByteArray,
    val user: ByteArray,
    val authData: ByteArray,
    val signature: ByteArray,
    val clientDataJSON: ByteArray?,
)

class PasskeyService(
    private val store: PasskeyStore,
    private val generations: RevocationGenerationTracker,
    private val signer: SigningBackend = PasskeySigner,
) {
    fun register(request: Ceremony, options: RegistrationOptions, generation: Long): Registration {
        generations.requireCurrent(generation)
        val ceremony = CeremonyValidator.validate(request, true)
        require(options.user.size in 1..64 && options.algorithms.size <= 64)
        validateIds(options.exclude)
        val existing = store.byRp(ceremony.rpId)
        try {
            require(existing.none { options.exclude.containsId(it.id) })
        } finally {
            existing.forEach(PasskeyRecord::clearSecrets)
        }
        val algorithm = options.algorithms.first(signer::supports)
        val key = signer.generate(algorithm)
        require(key.publicKey.algorithm == algorithm)
        val id = PasskeySigner.randomId()
        val record = PasskeyRecord(
            id,
            ceremony.rpId,
            options.user.copyOf(),
            key,
            options.discoverable,
            options.backupEligible,
        )
        return try {
            val auth = AuthenticatorData.registration(hashRp(record.rpId), id, key.publicKey, record.eligible)
            store.insert(record, options.exclude) { generations.requireCurrent(generation) }
            generations.requireCurrent(generation)
            Registration(id.copyOf(), AuthenticatorData.attest(auth), ceremony.clientDataJSON)
        } finally {
            record.clearSecrets()
        }
    }

    fun candidates(request: Ceremony, allow: List<ByteArray>, generation: Long): List<PasskeyCandidate> {
        generations.requireCurrent(generation)
        val ceremony = CeremonyValidator.validate(request, false)
        val matched = matches(ceremony.rpId, allow)
        val candidates = try {
            matched.map {
                PasskeyCandidate(it.id.copyOf(), it.user.copyOf(), it.key.publicKey.algorithm)
            }
        } finally {
            matched.forEach(PasskeyRecord::clearSecrets)
        }
        generations.requireCurrent(generation)
        return candidates
    }

    private fun matches(rpId: String, allow: List<ByteArray>): List<PasskeyRecord> {
        validateIds(allow)
        val loaded = store.byRp(rpId)
        val kept = ArrayList<PasskeyRecord>(loaded.size)
        for (record in loaded) {
            val include = record.rpId == rpId &&
                (if (allow.isEmpty()) record.discoverable else allow.containsId(record.id))
            if (include) kept.add(record) else record.clearSecrets()
        }
        return kept
    }

    fun assert(
        request: Ceremony,
        selectedId: ByteArray,
        allow: List<ByteArray>,
        generation: Long,
    ): Assertion {
        generations.requireCurrent(generation)
        val ceremony = CeremonyValidator.validate(request, false)
        val matched = matches(ceremony.rpId, allow)
        return try {
            val record = matched.single { it.id.contentEquals(selectedId) }
            val counter = when (record.key.privateKey.kind) {
                PasskeyKeyKind.HARDWARE_BOUND ->
                    store.reserveHardwareCounter(record).also { require(it in 1..0xffffffffL) }
                PasskeyKeyKind.SOFTWARE -> 0L
            }
            val auth = AuthenticatorData.assertion(hashRp(record.rpId), counter, record.eligible, record.backedUp)
            generations.requireCurrent(generation)
            val message = auth + ceremony.clientDataHash
            val signature = signer.sign(record.key.publicKey.algorithm, record.key.privateKey, message)
            generations.requireCurrent(generation)
            Assertion(record.id.copyOf(), record.user.copyOf(), auth, signature, ceremony.clientDataJSON)
        } finally {
            matched.forEach(PasskeyRecord::clearSecrets)
        }
    }

    private fun hashRp(rp: String) = PasskeySigner.sha256(rp.encodeToByteArray())
    private fun validateIds(ids: List<ByteArray>) = require(ids.size <= 128 && ids.all { it.size in 1..1023 })
    private fun List<ByteArray>.containsId(id: ByteArray) = any { it.contentEquals(id) }
}

/** Gate shared by logical export and authenticated restore. Version 1 carries portable PKCS#8 software keys. */
class PasskeyBackupExportPolicy(val optedIn: Boolean, val encryptedAndAuthenticated: Boolean, val version: Int) {
    fun permits(record: PasskeyRecord): Boolean = optedIn && encryptedAndAuthenticated && version == 1 &&
        record.eligible && record.key.privateKey is SigningKey.Software
}

/** Invoke inside the store transaction holding the credential's counter. */
fun nextHardwareCounter(previous: Long): Long {
    check(previous in 0 until 0xffffffffL) { "Hardware counter exhausted or invalid. Register a new credential." }
    return previous + 1
}
