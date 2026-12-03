package com.passvault.core.crypto

/**
 * Core cryptographic engine interface.
 * All crypto operations go through this interface.
 */
interface CryptoEngine {
    /**
     * Derive key from password using Argon2id.
     * Returns the derived key and the parameters used.
     */
    suspend fun deriveKey(
        password: ByteArray,
        salt: ByteArray,
        opsLimit: Int,
        memLimit: Int,
    ): Result<DerivedKey>

    /**
     * Generate random bytes.
     */
    suspend fun generateRandom(size: Int): Result<ByteArray>

    /**
     * Generate a cryptographically secure random master key.
     */
    suspend fun generateMasterKey(): Result<ByteArray>

    /**
     * Encrypt data with XChaCha20-Poly1305.
     */
    suspend fun encrypt(
        plaintext: ByteArray,
        key: ByteArray,
        associatedData: ByteArray? = null,
    ): Result<EncryptedData>

    /**
     * Decrypt data with XChaCha20-Poly1305.
     * Authentication failures are reported as [CiphertextAuthenticationException].
     */
    suspend fun decrypt(
        ciphertext: ByteArray,
        nonce: ByteArray,
        key: ByteArray,
        associatedData: ByteArray? = null,
    ): Result<ByteArray>

    /**
     * Derive a domain-separated subkey from a master key.
     *
     * The implementation uses libsodium's keyed BLAKE2b (`crypto_generichash`)
     * rather than a password KDF.  Callers must provide a stable, purpose-specific
     * context (for example `record:<id>`).
     */
    suspend fun deriveSubkey(
        masterKey: ByteArray,
        context: String,
        size: Int = 32,
    ): Result<ByteArray>

    /**
     * Compare two byte arrays in constant time.
     */
    suspend fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean

    /**
     * Securely wipe sensitive data.
     * Note: Best effort on managed runtimes.
     */
    fun secureWipe(data: ByteArray)

    /**
     * Benchmark Argon2 parameters for this device.
     * Returns recommended parameters for interactive use.
     */
    suspend fun benchmarkArgon2(): Argon2Parameters
}

/** The supplied key, nonce, associated data, or ciphertext did not authenticate. */
class CiphertextAuthenticationException : IllegalArgumentException("Ciphertext authentication failed")

data class DerivedKey(
    val key: ByteArray,
    val salt: ByteArray,
    val opsLimit: Int,
    val memLimit: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is DerivedKey &&
            key.constantTimeContentEquals(other.key) &&
            salt.constantTimeContentEquals(other.salt) &&
            opsLimit == other.opsLimit &&
            memLimit == other.memLimit

    override fun hashCode(): Int {
        var result = key.contentHashCode()
        result = 31 * result + salt.contentHashCode()
        result = 31 * result + opsLimit
        return 31 * result + memLimit
    }

    override fun toString(): String =
        "DerivedKey(key=[REDACTED:${key.size}B], salt=[REDACTED:${salt.size}B], " +
            "opsLimit=$opsLimit, memLimit=$memLimit)"

    fun clear() {
        key.fill(0)
        salt.fill(0)
    }
}

data class EncryptedData(
    val ciphertext: ByteArray,
    val nonce: ByteArray,
    val tag: ByteArray, // Poly1305 tag
) {
    override fun equals(other: Any?): Boolean =
        other is EncryptedData &&
            ciphertext.constantTimeContentEquals(other.ciphertext) &&
            nonce.contentEquals(other.nonce) &&
            tag.constantTimeContentEquals(other.tag)

    override fun hashCode(): Int {
        var result = ciphertext.contentHashCode()
        result = 31 * result + nonce.contentHashCode()
        return 31 * result + tag.contentHashCode()
    }

    override fun toString(): String =
        "EncryptedData(ciphertext=[REDACTED:${ciphertext.size}B], " +
            "nonce=[REDACTED:${nonce.size}B], tag=[REDACTED:${tag.size}B])"

    fun clear() {
        ciphertext.fill(0)
        nonce.fill(0)
        tag.fill(0)
    }
}

data class Argon2Parameters(
    val opsLimit: Int,
    val memLimit: Int, // in bytes
) {
    companion object {
        /**
         * Interactive use - moderate security, fast unlock.
         * ~100ms on modern hardware.
         */
        val INTERACTIVE = Argon2Parameters(
            opsLimit = 3,
            memLimit = 64 * 1024 * 1024, // 64 MB
        )

        /**
         * Moderate use - balanced security and performance.
         * ~500ms on modern hardware.
         */
        val MODERATE = Argon2Parameters(
            opsLimit = 3,
            memLimit = 256 * 1024 * 1024, // 256 MB
        )

        /**
         * Sensitive use - high security.
         * ~1-2s on modern hardware.
         */
        val SENSITIVE = Argon2Parameters(
            opsLimit = 4,
            memLimit = 1024 * 1024 * 1024, // 1 GB
        )

        /**
         * Minimum acceptable parameters.
         */
        val MINIMUM = Argon2Parameters(
            opsLimit = 2,
            memLimit = 32 * 1024 * 1024, // 32 MB
        )
    }
}

/**
 * Vault key hierarchy.
 */
class VaultKeyHierarchy(
    private val cryptoEngine: CryptoEngine,
) {
    /**
     * The Vault Encryption Key (VEK) - random 256-bit key.
     * Generated once at vault creation.
     */
    suspend fun generateVEK(): Result<ByteArray> {
        return cryptoEngine.generateMasterKey()
    }

    /**
     * Wrap VEK with Key Encryption Key (derived from master password).
     */
    suspend fun wrapVEK(
        vek: ByteArray,
        kek: ByteArray,
    ): Result<WrappedKey> {
        if (vek.size != VEK_BYTES) return Result.failure(IllegalArgumentException("VEK must be 32 bytes"))
        return cryptoEngine.encrypt(vek, kek, "VEK_WRAP".encodeToByteArray())
            .map { encrypted ->
                try {
                    WrappedKey(encrypted.ciphertext.copyOf(), encrypted.nonce.copyOf())
                } finally {
                    encrypted.clear()
                }
            }
    }

    /**
     * Unwrap VEK with Key Encryption Key.
     */
    suspend fun unwrapVEK(
        wrapped: WrappedKey,
        kek: ByteArray,
    ): Result<ByteArray> {
        return cryptoEngine.decrypt(
            wrapped.ciphertext,
            wrapped.nonce,
            kek,
            "VEK_WRAP".encodeToByteArray(),
        ).mapCatching { vek ->
            if (vek.size != VEK_BYTES) {
                cryptoEngine.secureWipe(vek)
                throw IllegalArgumentException("VEK must be 32 bytes")
            }
            vek
        }
    }

    /**
     * Derive record encryption key from VEK.
     */
    suspend fun deriveRecordKey(
        vek: ByteArray,
        recordId: String,
    ): Result<ByteArray> {
        return cryptoEngine.deriveSubkey(
            vek,
            "record:$recordId",
            32,
        )
    }

    /**
     * Derive attachment encryption key from VEK.
     */
    suspend fun deriveAttachmentKey(
        vek: ByteArray,
        attachmentId: String,
    ): Result<ByteArray> {
        return cryptoEngine.deriveSubkey(
            vek,
            "attachment:$attachmentId",
            32,
        )
    }

    /**
     * Derive backup encryption key from VEK.
     */
    suspend fun deriveBackupKey(
        vek: ByteArray,
    ): Result<ByteArray> {
        return cryptoEngine.deriveSubkey(
            vek,
            "backup",
            32,
        )
    }

    /**
     * Derive search index key from VEK.
     */
    suspend fun deriveSearchKey(
        vek: ByteArray,
    ): Result<ByteArray> {
        return cryptoEngine.deriveSubkey(
            vek,
            "search",
            32,
        )
    }

    /**
     * Derive duplicate detection key from VEK.
     */
    suspend fun deriveDuplicateKey(
        vek: ByteArray,
    ): Result<ByteArray> {
        return cryptoEngine.deriveSubkey(
            vek,
            "duplicate",
            32,
        )
    }
}

data class WrappedKey(
    val ciphertext: ByteArray,
    val nonce: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is WrappedKey &&
            ciphertext.constantTimeContentEquals(other.ciphertext) &&
            nonce.contentEquals(other.nonce)

    override fun hashCode(): Int =
        31 * ciphertext.contentHashCode() + nonce.contentHashCode()

    override fun toString(): String =
        "WrappedKey(ciphertext=[REDACTED:${ciphertext.size}B], nonce=[REDACTED:${nonce.size}B])"

    fun clear() {
        ciphertext.fill(0)
        nonce.fill(0)
    }
}

/**
 * Canonical representation used when encrypted values are persisted.
 *
 * `EncryptedData` keeps the tag as a separate field for API compatibility, while
 * the libsodium AEAD implementation returns an authenticated ciphertext that
 * already contains the tag.  This adapter makes the on-disk representation
 * unambiguous and reads the duplicated-tag representation written by older builds.
 */
object CryptoEnvelope {
    private const val MAGIC_SIZE = 4
    private val MAGIC = byteArrayOf(0x50, 0x56, 0x02, 0x00)
    private val PADDED_MAGIC = byteArrayOf(0x50, 0x56, 0x03, 0x00)
    private const val TAG_SIZE = 16

    fun encode(encrypted: EncryptedData): ByteArray {
        require(encrypted.tag.size == TAG_SIZE) { "AEAD tags must be exactly $TAG_SIZE bytes" }
        return if (encrypted.ciphertext.startsWithSupportedMagic()) {
            require(
                encrypted.ciphertext.size >= MAGIC_SIZE + TAG_SIZE &&
                    encrypted.ciphertext.endsWith(encrypted.tag),
            ) { "Versioned ciphertext does not contain its authentication tag" }
            encrypted.ciphertext.copyOf()
        } else {
            encrypted.ciphertext + encrypted.tag
        }
    }

    /**
     * Returns true only for a structurally valid versioned AEAD payload.
     * Authentication is still performed by [CryptoEngine.decrypt]; this check
     * lets import boundaries reject legacy, truncated, or unversioned records
     * before they can replace a healthy vault.
     */
    fun isSupportedPayload(stored: ByteArray): Boolean {
        if (!stored.startsWithSupportedMagic()) return false
        val normalizedSize =
            if (stored.hasDuplicatedTrailingTag()) stored.size - TAG_SIZE else stored.size
        return normalizedSize >= MAGIC_SIZE + TAG_SIZE
    }

    /** Includes room for the duplicate tag in historical envelopes. Check before allocating a copy. */
    internal fun fitsBodyLimit(stored: ByteArray, maximumBodySize: Int): Boolean =
        stored.size.toLong() <= maximumBodySize.toLong() + MAGIC_SIZE + TAG_SIZE * 2

    /** Returns true when [stored] carries the padded variable-payload marker. */
    fun isPaddedPayload(stored: ByteArray): Boolean = stored.startsWith(PADDED_MAGIC)

    /**
     * Normalizes a stored payload before passing it to `CryptoEngine.decrypt`.
     *
     * New AEAD values are already `MAGIC || ciphertext || tag`.  Older PassVault
     * records may be `MAGIC || ciphertext || tag || tag`; the final duplicate tag
     * is removed only when it is byte-for-byte identical to the preceding tag.
     * Fake/test engines use an unversioned ciphertext plus a trailing tag.
     */
    fun normalize(stored: ByteArray): ByteArray {
        val isVersioned = stored.startsWithSupportedMagic()
        val normalized = when {
            isVersioned && stored.hasDuplicatedTrailingTag() -> {
                stored.copyOfRange(0, stored.size - TAG_SIZE)
            }
            isVersioned -> stored.copyOf()
            stored.size >= TAG_SIZE -> stored.copyOfRange(0, stored.size - TAG_SIZE)
            else -> stored.copyOf()
        }
        if (normalized.startsWith(PADDED_MAGIC)) MAGIC.copyInto(normalized)
        return normalized
    }

    /** Converts a canonical v2 payload into the padded v3 marker. */
    fun markPadded(stored: ByteArray): ByteArray {
        require(stored.startsWith(MAGIC)) { "Expected a canonical v2 ciphertext" }
        require(!stored.hasDuplicatedTrailingTag()) { "Expected exactly one authentication tag" }
        return stored.copyOf().also { padded -> PADDED_MAGIC.copyInto(padded) }
    }

    private fun ByteArray.startsWithSupportedMagic(): Boolean = startsWith(MAGIC) || startsWith(PADDED_MAGIC)

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { index -> this[index] == prefix[index] }

    private fun ByteArray.endsWith(suffix: ByteArray): Boolean =
        size >= suffix.size && constantTimeRangeEquals(size - suffix.size, suffix, 0, suffix.size)

    private fun ByteArray.hasDuplicatedTrailingTag(): Boolean {
        if (size < MAGIC_SIZE + TAG_SIZE * 2) return false
        val lastStart = size - TAG_SIZE
        val previousStart = lastStart - TAG_SIZE
        return constantTimeRangeEquals(lastStart, this, previousStart, TAG_SIZE)
    }
}

internal fun ByteArray.constantTimeContentEquals(other: ByteArray): Boolean =
    size == other.size && constantTimeRangeEquals(0, other, 0, size)

private fun ByteArray.constantTimeRangeEquals(start: Int, other: ByteArray, otherStart: Int, count: Int): Boolean {
    var difference = 0
    for (offset in 0 until count) {
        difference = difference or (this[start + offset].toInt() xor other[otherStart + offset].toInt())
    }
    return difference == 0
}

private const val VEK_BYTES = 32
