package com.passvault.core.mcp

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.PaddedPayload
import com.passvault.desktop.security.createOrHardenPrivateDesktopDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

@Serializable
private data class McpRouteDocument(
    val version: Int = 1,
    val routes: Map<String, List<String>> = emptyMap(),
)

/**
 * Encrypted cross-process index mapping `tokenId -> List<slotHandle>` so headless `passvault-mcp`
 * locates the target vault slot(s) immediately without scanning unrelated files.
 *
 * Protected with owner-only `0700`/`0600` permissions, symlink rejection, atomic temp-file move,
 * and an OS `FileChannel` lock at `<mcpDir>/.routes.lock`.
 */
class McpTokenRouteIndex(
    private val mcpDirectory: Path,
    private val crypto: CryptoEngine,
    private val keyProvider: suspend () -> ByteArray,
) {
    private val mutex = Mutex()
    private val indexFile: Path get() = mcpDirectory.resolve(INDEX_FILE_NAME)

    suspend fun lookup(tokenId: String): List<String> = withFileLock {
        readUnlocked().routes[tokenId].orEmpty()
    }

    suspend fun register(tokenId: String, vaultHandles: List<String>) = withFileLock {
        val current = readUnlocked()
        val updated = current.copy(routes = current.routes + (tokenId to vaultHandles.distinct().sorted()))
        writeUnlocked(updated)
    }

    suspend fun remove(tokenId: String) = withFileLock {
        val current = readUnlocked()
        if (tokenId in current.routes) {
            writeUnlocked(current.copy(routes = current.routes - tokenId))
        }
    }

    suspend fun removeVaultHandle(vaultHandle: String) = withFileLock {
        val current = readUnlocked()
        val pruned = current.routes.mapValues { (_, handles) ->
            handles.filterNot { it == vaultHandle }
        }.filterValues { it.isNotEmpty() }
        if (pruned != current.routes) {
            writeUnlocked(current.copy(routes = pruned))
        }
    }

    private suspend fun <T> withFileLock(block: suspend () -> T): T = mutex.withLock {
        val dir = withContext(Dispatchers.IO) { createOrHardenPrivateDesktopDirectory(mcpDirectory) }
        val lockPath = dir.resolve(LOCK_FILE_NAME)
        val (channel, lock) = withContext(Dispatchers.IO) {
            check(!Files.isSymbolicLink(lockPath)) { "MCP route lock must not be a symlink" }
            val ch = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            var acquired = false
            try {
                hardenFile0600(lockPath)
                val fl = ch.lock()
                acquired = true
                ch to fl
            } finally {
                if (!acquired) runCatching { ch.close() }
            }
        }
        try {
            block()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { lock.release() }
                runCatching { channel.close() }
            }
        }
    }

    private suspend fun readUnlocked(): McpRouteDocument {
        val bytes = withContext(Dispatchers.IO) {
            if (!Files.exists(indexFile, LinkOption.NOFOLLOW_LINKS)) return@withContext null
            check(!Files.isSymbolicLink(indexFile) && Files.isRegularFile(indexFile, LinkOption.NOFOLLOW_LINKS)) {
                "MCP route index must be a regular file"
            }
            val size = Files.size(indexFile)
            require(size in (NONCE_BYTES + 1L)..MAX_FILE_BYTES) { "Invalid MCP route index size" }
            Files.readAllBytes(indexFile)
        } ?: return McpRouteDocument()

        val nonce = bytes.copyOfRange(0, NONCE_BYTES)
        val payload = bytes.copyOfRange(NONCE_BYTES, bytes.size)
        require(CryptoEnvelope.isPaddedPayload(payload)) { "Corrupt MCP route index envelope" }
        val key = keyProvider()
        val plaintext = try {
            PaddedPayload.decrypt(crypto, payload, nonce, key, AAD, MAX_JSON_BYTES).getOrThrow()
        } finally {
            key.fill(0)
        }
        return try {
            Json.decodeFromString<McpRouteDocument>(plaintext.decodeToString(throwOnInvalidSequence = true))
                .also { require(it.version == 1) { "Unsupported MCP route index version" } }
        } finally {
            plaintext.fill(0)
        }
    }

    private suspend fun writeUnlocked(doc: McpRouteDocument) {
        val plaintext = Json.encodeToString(McpRouteDocument.serializer(), doc).encodeToByteArray()
        val encrypted = try {
            val key = keyProvider()
            try {
                PaddedPayload.encrypt(crypto, plaintext, key, AAD, MAX_JSON_BYTES).getOrThrow()
            } finally {
                key.fill(0)
            }
        } finally {
            plaintext.fill(0)
        }
        withContext(Dispatchers.IO) {
            val tmp = mcpDirectory.resolve("$INDEX_FILE_NAME.tmp")
            try {
                Files.deleteIfExists(tmp)
                check(!Files.isSymbolicLink(tmp))
                val out = encrypted.nonce + CryptoEnvelope.encode(encrypted)
                writeNewFile0600(tmp, out)
                Files.move(tmp, indexFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                hardenFile0600(indexFile)
            } finally {
                encrypted.clear()
                runCatching { Files.deleteIfExists(tmp) }
            }
        }
    }

    private fun writeNewFile0600(path: Path, bytes: ByteArray) {
        val opts = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        val channel = if (Files.getFileStore(path.parent).supportsFileAttributeView("posix")) {
            val attrs = PosixFilePermissions.asFileAttribute(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
            Files.newByteChannel(path, opts, attrs)
        } else {
            Files.newByteChannel(path, opts)
        }
        channel.use { ch ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) ch.write(buf)
        }
    }

    private fun hardenFile0600(path: Path) {
        Files.getFileAttributeView(path, PosixFileAttributeView::class.java)?.setPermissions(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )
    }

    companion object {
        private const val INDEX_FILE_NAME = "token-routes.bin"
        private const val LOCK_FILE_NAME = ".routes.lock"
        private const val NONCE_BYTES = 24
        private const val MAX_JSON_BYTES = 512 * 1024
        private val MAX_FILE_BYTES = NONCE_BYTES + PaddedPayload.maximumEncodedSize(MAX_JSON_BYTES).toLong() + 20
        private val AAD = "passvault:mcp-routes:v1".encodeToByteArray()

        fun defaultMcpDirectory(): Path =
            Path.of(System.getProperty("user.home"), ".passvault", "mcp")
    }
}
