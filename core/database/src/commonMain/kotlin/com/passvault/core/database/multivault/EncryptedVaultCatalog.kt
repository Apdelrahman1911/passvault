package com.passvault.core.database.multivault

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.PaddedPayload
import com.passvault.core.database.withCrossProcessFileLock
import com.passvault.core.domain.vault.VaultCatalogEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path
import okio.buffer
import okio.use

@Serializable
internal data class CatalogDocument(
    val version: Int,
    val entries: List<VaultCatalogEntry>,
    val selected: String?,
    val retired: List<VaultCatalogEntry> = emptyList(),
    val pendingWipes: List<VaultCatalogEntry> = emptyList(),
) {
    override fun toString(): String = "CatalogDocument([REDACTED])"
}

/** App-private catalog store synchronized across Desktop processes via an OS file lock. */
internal class EncryptedVaultCatalog(
    private val path: Path,
    private val crypto: CryptoEngine,
    private val keyCopy: suspend () -> ByteArray,
    private val fs: FileSystem = FileSystem.SYSTEM,
) {
    private val lockPath = (requireNotNull(path.parent) / CATALOG_LOCK_FILE).toString()

    private suspend fun <T> withCatalogLock(block: suspend () -> T): T =
        if (fs === FileSystem.SYSTEM) withCrossProcessFileLock(lockPath, block) else block()

    suspend fun read(): CatalogDocument = withCatalogLock {
        val metadata = fs.metadataOrNull(path) ?: return@withCatalogLock CatalogDocument(1, emptyList(), null)
        val size = requireNotNull(metadata.size)
        require(metadata.isRegularFile && metadata.symlinkTarget == null && size in NONCE_BYTES + 1L..MAX_BYTES)
        val (nonce, payload) = fs.source(path).buffer().use {
            val pair = it.readByteArray(NONCE_BYTES.toLong()) to it.readByteArray(size - NONCE_BYTES)
            check(it.exhausted())
            pair
        }
        require(CryptoEnvelope.isPaddedPayload(payload))
        val key = keyCopy()
        val clear = try {
            PaddedPayload.decrypt(crypto, payload, nonce, key, AAD, MAX_JSON).getOrThrow()
        } finally {
            key.fill(0)
        }
        return@withCatalogLock try {
            Json.decodeFromString<CatalogDocument>(clear.decodeToString(throwOnInvalidSequence = true))
                .also { require(it.version == 1) }
        } finally {
            clear.fill(0)
        }
    }

    suspend fun write(document: CatalogDocument) = withCatalogLock {
        val clear = Json.encodeToString(document).encodeToByteArray()
        val encrypted = try {
            val key = keyCopy()
            try {
                PaddedPayload.encrypt(crypto, clear, key, AAD, MAX_JSON).getOrThrow()
            } finally {
                key.fill(0)
            }
        } finally {
            clear.fill(0)
        }
        val temporary = requireNotNull(path.parent) / (path.name + ".tmp")
        try {
            fs.delete(temporary)
            fs.openReadWrite(temporary, mustCreate = true).use { file ->
                file.sink().buffer().use { sink ->
                    sink.write(encrypted.nonce)
                    sink.write(CryptoEnvelope.encode(encrypted))
                    sink.flush()
                    file.flush()
                }
            }
            fs.atomicMove(temporary, path)
        } finally {
            encrypted.clear()
            fs.delete(temporary)
        }
    }

    private companion object {
        const val CATALOG_LOCK_FILE = ".catalog.lock"
        const val NONCE_BYTES = 24
        const val MAX_JSON = 1024 * 1024
        val MAX_BYTES = NONCE_BYTES + PaddedPayload.maximumEncodedSize(MAX_JSON).toLong() + 20
        val AAD = "passvault:local-catalog:v1".encodeToByteArray()
    }
}
