package com.passvault.core.database.backup

import com.passvault.core.crypto.Argon2Parameters
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.DerivedKey
import com.passvault.core.domain.model.BackupPasswordPolicy
import com.passvault.core.domain.model.SensitiveText
import okio.Buffer
import okio.HashingSink
import okio.blackholeSink

internal object BackupRecordType {
    const val MANIFEST = 1
    const val METADATA = 2
    const val FOLDER = 3
    const val TAG = 4
    const val CREDENTIAL = 5
    const val CREDENTIAL_FOLDER_REFERENCE = 6
    const val CREDENTIAL_TAG_REFERENCE = 7
    const val ATTACHMENT = 8
    const val PASSWORD_HISTORY = 9
    const val METADATA_END = 10
    const val ATTACHMENT_START = 11
    const val ATTACHMENT_CONTENT = 12
    const val ATTACHMENT_END = 13
    const val FINAL = 14

    const val ITEM_COUNTS = 15
    const val STATE = 16
    const val HISTORY = 17
    const val TEMPLATE = 18

    const val PASSKEY_COUNTS = 19
    const val PORTABLE_PASSKEY = 20

    fun isValid(type: Int): Boolean = type in MANIFEST..PORTABLE_PASSKEY
}

internal data class BackupRecord(
    val type: Int,
    val index: Long,
    val plaintext: ByteArray,
)

internal class BackupV2Writer private constructor(
    private val sink: BackupContentSink,
    private val cryptoEngine: CryptoEngine,
    private val derivedKey: DerivedKey,
    private val authenticatedHeader: ByteArray,
    val version: Int,
) {
    private var recordIndex = 0L
    private var writtenBytes = authenticatedHeader.size.toLong()

    suspend fun writeRecord(type: Int, plaintext: ByteArray) {
        requireValidBackupRecordPlaintextSize(type, plaintext.size)
        val associatedData = recordAssociatedData(type, recordIndex, plaintext.size)
        val encrypted = try {
            cryptoEngine.encrypt(plaintext, derivedKey.key, associatedData).getOrThrow()
        } finally {
            cryptoEngine.secureWipe(associatedData)
        }
        try {
            require(encrypted.nonce.size == NONCE_BYTES)
            require(encrypted.ciphertext.size == plaintext.size + ENCRYPTION_OVERHEAD_BYTES)
            val header = Buffer()
                .writeByte(type)
                .writeLong(recordIndex)
                .writeInt(plaintext.size)
                .write(encrypted.nonce)
                .writeInt(encrypted.ciphertext.size)
                .readByteArray()
            try {
                writeBounded(header)
                writeBounded(encrypted.ciphertext)
            } finally {
                cryptoEngine.secureWipe(header)
            }
            recordIndex++
        } finally {
            encrypted.clear()
        }
    }

    fun nextRecordIndex(): Long = recordIndex

    fun clear() {
        derivedKey.clear()
        cryptoEngine.secureWipe(authenticatedHeader)
    }

    private suspend fun writeBounded(bytes: ByteArray) {
        val nextSize = writtenBytes + bytes.size
        require(nextSize <= BackupLimits.MAX_BACKUP_BYTES)
        sink.write(bytes, bytes.size)
        writtenBytes = nextSize
    }

    private fun recordAssociatedData(type: Int, index: Long, plaintextSize: Int): ByteArray = Buffer()
        .write(authenticatedHeader)
        .writeUtf8(if (version == 3) "passvault:backup-record:v3" else RECORD_AAD_DOMAIN)
        .writeByte(type)
        .writeLong(index)
        .writeInt(plaintextSize)
        .readByteArray()

    companion object {
        suspend fun create(
            sink: BackupContentSink,
            password: SensitiveText,
            cryptoEngine: CryptoEngine,
            version: Int = 2,
        ): BackupV2Writer {
            require(version in 2..3)
            require(BackupPasswordPolicy.acceptsNew(password))
            var passwordBytes: ByteArray? = null
            var salt: ByteArray? = null
            var derivedKey: DerivedKey? = null
            var header: ByteArray? = null
            return try {
                val parameters = cryptoEngine.benchmarkArgon2().requireSupportedV2Profile()
                salt = cryptoEngine.generateRandom(SALT_BYTES).getOrThrow()
                passwordBytes = password.toUtf8ByteArray()
                derivedKey = cryptoEngine.deriveKey(
                    password = passwordBytes,
                    salt = salt,
                    opsLimit = parameters.opsLimit,
                    memLimit = parameters.memLimit,
                ).getOrThrow()
                header = Buffer()
                    .write(if (version == 3) BACKUP_V3_MAGIC else MAGIC)
                    .writeInt(version)
                    .writeInt(parameters.opsLimit)
                    .writeInt(parameters.memLimit)
                    .writeInt(PARALLELISM)
                    .writeInt(BackupLimits.RECORD_PLAINTEXT_BYTES)
                    .write(salt)
                    .readByteArray()
                sink.write(header, header.size)
                BackupV2Writer(
                    sink = sink,
                    cryptoEngine = cryptoEngine,
                    derivedKey = derivedKey,
                    version = version,
                    authenticatedHeader = header,
                ).also {
                    derivedKey = null
                    header = null
                }
            } finally {
                passwordBytes?.let(cryptoEngine::secureWipe)
                salt?.let(cryptoEngine::secureWipe)
                derivedKey?.clear()
                header?.let(cryptoEngine::secureWipe)
            }
        }
    }
}

internal class BackupV2Reader private constructor(
    private val source: BackupContentSource,
    private val cryptoEngine: CryptoEngine,
    private val derivedKey: DerivedKey,
    private val authenticatedHeader: ByteArray,
    val version: Int,
    private val declaredSizeBytes: Long?,
    private var consumedBytes: Long,
) {
    private var expectedRecordIndex = 0L
    private val metadataTranscriptSink = HashingSink.sha256(blackholeSink())
    private var transcriptFinalized = false

    init {
        writeTranscriptBytes(authenticatedHeader)
    }

    suspend fun readRecord(
        expectedType: Int,
        includeInMetadataTranscript: Boolean = false,
    ): BackupRecord {
        require(BackupRecordType.isValid(expectedType))
        val type = readByte()
        require(BackupRecordType.isValid(type))
        require(type == expectedType)
        val index = readLong()
        val plaintextSize = readInt()
        require(index == expectedRecordIndex)
        requireValidBackupRecordPlaintextSize(type, plaintextSize)
        val nonce = readExact(NONCE_BYTES)
        val ciphertextSize = readInt()
        require(ciphertextSize == plaintextSize + ENCRYPTION_OVERHEAD_BYTES)
        val ciphertext = readCiphertextExact(ciphertextSize)
        val associatedData = recordAssociatedData(type, index, plaintextSize)
        return try {
            val plaintext = cryptoEngine.decrypt(
                ciphertext = ciphertext,
                nonce = nonce,
                key = derivedKey.key,
                associatedData = associatedData,
            ).getOrThrow()
            require(plaintext.size == plaintextSize)
            if (includeInMetadataTranscript) {
                require(!transcriptFinalized)
                writeRecordProof(type, index, plaintextSize, nonce, ciphertext)
            }
            expectedRecordIndex++
            BackupRecord(type, index, plaintext)
        } finally {
            cryptoEngine.secureWipe(nonce)
            cryptoEngine.secureWipe(ciphertext)
            cryptoEngine.secureWipe(associatedData)
        }
    }

    suspend fun requireExhausted() {
        val probe = ByteArray(1)
        try {
            require(source.read(probe) == -1)
            declaredSizeBytes?.let { require(consumedBytes == it) }
        } finally {
            cryptoEngine.secureWipe(probe)
        }
    }

    fun metadataTranscript(): ByteArray {
        check(!transcriptFinalized)
        transcriptFinalized = true
        return metadataTranscriptSink.hash.toByteArray()
    }

    suspend fun close() {
        derivedKey.clear()
        cryptoEngine.secureWipe(authenticatedHeader)
        metadataTranscriptSink.close()
        source.close()
    }

    private fun writeRecordProof(
        type: Int,
        index: Long,
        plaintextSize: Int,
        nonce: ByteArray,
        ciphertext: ByteArray,
    ) {
        require(ciphertext.size >= TRANSCRIPT_TAG_BYTES)
        val proof = Buffer()
            .writeInt(type)
            .writeLong(index)
            .writeInt(plaintextSize)
            .write(nonce)
            .write(ciphertext, ciphertext.size - TRANSCRIPT_TAG_BYTES, TRANSCRIPT_TAG_BYTES)
        metadataTranscriptSink.write(proof, proof.size)
    }

    private fun writeTranscriptBytes(bytes: ByteArray) {
        val source = Buffer().write(bytes)
        metadataTranscriptSink.write(source, source.size)
    }

    private suspend fun readByte(): Int = readExact(1).let { bytes ->
        try {
            bytes[0].toInt() and 0xff
        } finally {
            cryptoEngine.secureWipe(bytes)
        }
    }

    private suspend fun readInt(): Int = readExact(Int.SIZE_BYTES).let { bytes ->
        try {
            Buffer().write(bytes).readInt()
        } finally {
            cryptoEngine.secureWipe(bytes)
        }
    }

    private suspend fun readLong(): Long = readExact(Long.SIZE_BYTES).let { bytes ->
        try {
            Buffer().write(bytes).readLong()
        } finally {
            cryptoEngine.secureWipe(bytes)
        }
    }

    private suspend fun readExact(size: Int): ByteArray {
        requireReadableBytes(size)
        val bytes = ByteArray(size)
        var offset = 0
        var completed = false
        try {
            while (offset < size) {
                val temporary = ByteArray(minOf(READ_BUFFER_BYTES, size - offset))
                try {
                    val count = source.read(temporary)
                    require(count in 1..temporary.size)
                    temporary.copyInto(bytes, destinationOffset = offset, endIndex = count)
                    offset += count
                    consumedBytes += count
                } finally {
                    cryptoEngine.secureWipe(temporary)
                }
            }
            completed = true
            return bytes
        } finally {
            if (!completed) cryptoEngine.secureWipe(bytes)
        }
    }

    /**
     * Large ciphertext is accumulated in bounded chunks before its contiguous AEAD input is allocated.
     * This keeps a short or size-misreporting source from triggering the full unauthenticated allocation.
     */
    private suspend fun readCiphertextExact(size: Int): ByteArray {
        if (size <= MAX_DIRECT_PREAUTH_ALLOCATION_BYTES) return readExact(size)
        requireReadableBytes(size)

        val chunks = mutableListOf<ByteArray>()
        val readBuffers = mutableMapOf<Int, ByteArray>()
        var currentChunk = ByteArray(minOf(READ_BUFFER_BYTES, size)).also(chunks::add)
        var currentOffset = 0
        var storedBytes = 0
        var remainingBytes = size
        var result: ByteArray? = null
        var ownershipTransferred = false
        try {
            while (remainingBytes > 0) {
                val requestBytes = largestPowerOfTwoAtMost(minOf(READ_BUFFER_BYTES, remainingBytes))
                val readBuffer = readBuffers.getOrPut(requestBytes) { ByteArray(requestBytes) }
                val count = source.read(readBuffer)
                require(count in 1..readBuffer.size)
                consumedBytes += count
                remainingBytes -= count

                var sourceOffset = 0
                while (sourceOffset < count) {
                    if (currentOffset == currentChunk.size) {
                        currentChunk = ByteArray(minOf(READ_BUFFER_BYTES, size - storedBytes)).also(chunks::add)
                        currentOffset = 0
                    }
                    val copyBytes = minOf(currentChunk.size - currentOffset, count - sourceOffset)
                    readBuffer.copyInto(
                        destination = currentChunk,
                        destinationOffset = currentOffset,
                        startIndex = sourceOffset,
                        endIndex = sourceOffset + copyBytes,
                    )
                    currentOffset += copyBytes
                    sourceOffset += copyBytes
                    storedBytes += copyBytes
                }
            }

            require(storedBytes == size)
            val ciphertext = ByteArray(size)
            result = ciphertext
            var destinationOffset = 0
            chunks.forEach { chunk ->
                chunk.copyInto(ciphertext, destinationOffset = destinationOffset)
                destinationOffset += chunk.size
            }
            require(destinationOffset == size)
            ownershipTransferred = true
            return ciphertext
        } finally {
            chunks.forEach(cryptoEngine::secureWipe)
            readBuffers.values.forEach(cryptoEngine::secureWipe)
            if (!ownershipTransferred) result?.let(cryptoEngine::secureWipe)
        }
    }

    private fun requireReadableBytes(size: Int) {
        require(size >= 0)
        val requestedBytes = size.toLong()
        require(requestedBytes <= BackupLimits.MAX_BACKUP_BYTES - consumedBytes)
        declaredSizeBytes?.let { declaredBytes ->
            require(consumedBytes <= declaredBytes)
            require(requestedBytes <= declaredBytes - consumedBytes)
        }
    }

    private fun recordAssociatedData(type: Int, index: Long, plaintextSize: Int): ByteArray = Buffer()
        .write(authenticatedHeader)
        .writeUtf8(if (version == 3) "passvault:backup-record:v3" else RECORD_AAD_DOMAIN)
        .writeByte(type)
        .writeLong(index)
        .writeInt(plaintextSize)
        .readByteArray()

    companion object {
        suspend fun createAfterMagic(
            source: BackupContentSource,
            password: SensitiveText,
            cryptoEngine: CryptoEngine,
            magic: ByteArray,
        ): BackupV2Reader {
            require(BackupPasswordPolicy.acceptsExisting(password))
            require(magic.contentEquals(MAGIC) || magic.contentEquals(BACKUP_V3_MAGIC))
            val declaredSizeBytes = source.declaredSizeBytes
            declaredSizeBytes?.let { require(it in HEADER_BYTES.toLong()..BackupLimits.MAX_BACKUP_BYTES) }
            var passwordBytes: ByteArray? = null
            var salt: ByteArray? = null
            var derivedKey: DerivedKey? = null
            var remainingHeader: ByteArray? = null
            return try {
                remainingHeader = readHeaderRemainder(source, cryptoEngine)
                val headerReader = Buffer().write(remainingHeader)
                val version = headerReader.readInt()
                val opsLimit = headerReader.readInt()
                val memLimit = headerReader.readInt()
                val parallelism = headerReader.readInt()
                val chunkBytes = headerReader.readInt()
                salt = headerReader.readByteArray(SALT_BYTES.toLong())
                require(headerReader.exhausted())
                require(version == if (magic.contentEquals(MAGIC)) 2 else 3)
                require(isSupportedV2KdfProfile(opsLimit, memLimit))
                require(parallelism == PARALLELISM)
                require(chunkBytes == BackupLimits.RECORD_PLAINTEXT_BYTES)
                passwordBytes = password.toUtf8ByteArray()
                derivedKey = cryptoEngine.deriveKey(passwordBytes, salt, opsLimit, memLimit).getOrThrow()
                val authenticatedHeader = magic + remainingHeader
                BackupV2Reader(
                    source = source,
                    cryptoEngine = cryptoEngine,
                    derivedKey = derivedKey,
                    version = version,
                    authenticatedHeader = authenticatedHeader,
                    declaredSizeBytes = declaredSizeBytes,
                    consumedBytes = authenticatedHeader.size.toLong(),
                ).also { derivedKey = null }
            } finally {
                passwordBytes?.let(cryptoEngine::secureWipe)
                salt?.let(cryptoEngine::secureWipe)
                derivedKey?.clear()
                remainingHeader?.let(cryptoEngine::secureWipe)
                cryptoEngine.secureWipe(magic)
            }
        }

        private suspend fun readHeaderRemainder(
            source: BackupContentSource,
            cryptoEngine: CryptoEngine,
        ): ByteArray {
            val result = ByteArray(HEADER_BYTES - MAGIC.size)
            var offset = 0
            var completed = false
            try {
                while (offset < result.size) {
                    val temporary = ByteArray(minOf(READ_BUFFER_BYTES, result.size - offset))
                    try {
                        val count = source.read(temporary)
                        require(count in 1..temporary.size)
                        temporary.copyInto(result, destinationOffset = offset, endIndex = count)
                        offset += count
                    } finally {
                        cryptoEngine.secureWipe(temporary)
                    }
                }
                completed = true
                return result
            } finally {
                if (!completed) cryptoEngine.secureWipe(result)
            }
        }
    }
}

internal fun maximumBackupRecordPlaintextBytes(type: Int): Int = when (type) {
    BackupRecordType.MANIFEST,
    BackupRecordType.METADATA,
    BackupRecordType.FOLDER,
    BackupRecordType.TAG,
    BackupRecordType.CREDENTIAL,
    BackupRecordType.CREDENTIAL_FOLDER_REFERENCE,
    BackupRecordType.CREDENTIAL_TAG_REFERENCE,
    BackupRecordType.ATTACHMENT,
    BackupRecordType.PASSWORD_HISTORY,
    BackupRecordType.METADATA_END,
    -> BackupEntityBinaryCodec.maximumPlaintextBytes(type)
    BackupRecordType.ATTACHMENT_START,
    BackupRecordType.ATTACHMENT_END,
    -> BackupLimits.ATTACHMENT_CONTROL_PLAINTEXT_BYTES
    BackupRecordType.ATTACHMENT_CONTENT -> BackupLimits.RECORD_PLAINTEXT_BYTES
    BackupRecordType.PORTABLE_PASSKEY -> PasskeyBackupRecords.MAX_RECORD_BYTES
    BackupRecordType.PASSKEY_COUNTS, BackupRecordType.ITEM_COUNTS -> 3 * Int.SIZE_BYTES
    BackupRecordType.STATE, BackupRecordType.HISTORY, BackupRecordType.TEMPLATE -> MAX_ITEM_BACKUP_RECORD_BYTES
    BackupRecordType.FINAL -> BackupLimits.FINAL_RECORD_PLAINTEXT_BYTES
    else -> error("Unsupported backup record type")
}

internal fun requireValidBackupRecordPlaintextSize(type: Int, plaintextSize: Int) {
    require(BackupRecordType.isValid(type))
    require(plaintextSize in 0..maximumBackupRecordPlaintextBytes(type))
}

internal const val MAX_ITEM_BACKUP_RECORD_BYTES = 2 * 1024 * 1024 + 4096
internal val BACKUP_V3_MAGIC: ByteArray
    get() = byteArrayOf(0x50, 0x56, 0x42, 0x41, 0x43, 0x4b, 0x03, 0x00)

internal val BACKUP_V2_MAGIC: ByteArray
    get() = MAGIC.copyOf()

private fun Argon2Parameters.requireSupportedV2Profile(): Argon2Parameters = apply {
    require(isSupportedV2KdfProfile(opsLimit, memLimit))
}

private fun isSupportedV2KdfProfile(opsLimit: Int, memLimit: Int): Boolean =
    opsLimit in V2_MIN_ARGON2_OPS..V2_MAX_ARGON2_OPS && memLimit == V2_ARGON2_MEM

private const val RECORD_AAD_DOMAIN = "passvault:backup-record:v2"
private const val SALT_BYTES = 16
private const val NONCE_BYTES = 24
private const val ENCRYPTION_OVERHEAD_BYTES = 20
private const val TRANSCRIPT_TAG_BYTES = 16
private const val READ_BUFFER_BYTES = 64 * 1024
private const val MAX_DIRECT_PREAUTH_ALLOCATION_BYTES =
    BackupLimits.RECORD_PLAINTEXT_BYTES + ENCRYPTION_OVERHEAD_BYTES
private const val PARALLELISM = 1
private const val V2_MIN_ARGON2_OPS = 3
private const val V2_MAX_ARGON2_OPS = 4
private const val V2_ARGON2_MEM = 64 * 1024 * 1024
private val MAGIC = byteArrayOf(0x50, 0x56, 0x42, 0x41, 0x43, 0x4b, 0x02, 0x00)
private val HEADER_BYTES = MAGIC.size + Int.SIZE_BYTES * 5 + SALT_BYTES

private fun largestPowerOfTwoAtMost(value: Int): Int {
    require(value > 0)
    var result = 1
    while (result <= value / 2) result *= 2
    return result
}
