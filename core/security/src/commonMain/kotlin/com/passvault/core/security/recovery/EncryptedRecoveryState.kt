@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.core.security.recovery

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import kotlin.uuid.Uuid

/** App-private AEAD state. The platform supplies an owned copy of a device-protected key per call. */
class EncryptedRecoveryState(
    private val crypto: CryptoEngine,
    private val path: Path,
    vaultId: String,
    namespace: String,
    private val keyProvider: suspend () -> ByteArray,
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
) {
    private val aad = "PassVault/recovery-state/v1:${namespace.length}:$namespace:$vaultId".encodeToByteArray()
    private val mutex = Mutex()

    suspend fun read(): ByteArray? = mutex.withLock { readFile() }

    /** A single owner must use the same instance for transitions to this file. */
    suspend fun <T> update(transform: suspend (ByteArray?) -> Pair<ByteArray, T>): T = mutex.withLock {
        val prior = readFile()
        try {
            val (replacement, result) = transform(prior)
            try {
                replaceFile(replacement)
                result
            } finally {
                crypto.secureWipe(replacement)
            }
        } finally {
            prior?.let(crypto::secureWipe)
        }
    }

    private suspend fun readFile(): ByteArray? = withContext(Dispatchers.Default) {
        val metadata = fileSystem.metadataOrNull(path) ?: return@withContext null
        require(metadata.symlinkTarget == null && metadata.isRegularFile)
        require((metadata.size ?: 0L) in (NONCE_BYTES + 20).toLong()..MAX_FILE_BYTES)
        val key = keyProvider()
        try {
            require(key.size == 32)
            val (nonce, payload) = fileSystem.read(path) {
                val readNonce = readByteArray(NONCE_BYTES.toLong())
                val bytes = readByteArray(requireNotNull(metadata.size) - NONCE_BYTES)
                require(exhausted())
                readNonce to bytes
            }
            crypto.decrypt(CryptoEnvelope.normalize(payload), nonce, key, aad).getOrThrow()
        } finally {
            crypto.secureWipe(key)
        }
    }

    private suspend fun replaceFile(plain: ByteArray) = withContext(Dispatchers.Default) {
        require(plain.size <= MAX_PLAINTEXT_BYTES)
        val parent = requireNotNull(path.parent)
        val temp = parent / "${path.name}.${Uuid.random()}.tmp"
        val key = keyProvider()
        try {
            require(key.size == 32)
            val encrypted = crypto.encrypt(plain, key, aad).getOrThrow()
            try {
                fileSystem.createDirectories(parent)
                fileSystem.write(temp, mustCreate = true) {
                    write(encrypted.nonce)
                    write(CryptoEnvelope.encode(encrypted))
                }
                fileSystem.atomicMove(temp, path)
            } finally {
                encrypted.clear()
            }
        } finally {
            crypto.secureWipe(key)
            fileSystem.delete(temp, mustExist = false)
        }
    }

    private companion object {
        const val NONCE_BYTES = 24
        const val MAX_PLAINTEXT_BYTES = 2 * 1024 * 1024
        const val MAX_FILE_BYTES = MAX_PLAINTEXT_BYTES + NONCE_BYTES + 20L
    }
}


/** Composition root for a vault's local recovery state on Android, Desktop, or iOS. */
class RecoveryStateFiles(
    crypto: CryptoEngine,
    directory: Path,
    vaultId: String,
    keyProvider: suspend () -> ByteArray,
    fileSystem: FileSystem = FileSystem.SYSTEM,
) {
    val emergencyGrants =
        EncryptedRecoveryState(crypto, directory / "emergency-access.pvs", vaultId, "grants", keyProvider, fileSystem)
    val activeRecoveryKit =
        EncryptedRecoveryState(crypto, directory / "recovery-kit.pvs", vaultId, "kit", keyProvider, fileSystem)
}
