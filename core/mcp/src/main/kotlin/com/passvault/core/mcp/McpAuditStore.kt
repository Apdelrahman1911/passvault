package com.passvault.core.mcp

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.domain.mcp.McpAuditRecord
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
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Serializable
private data class SignedAuditLine(
    val record: McpAuditRecord,
    val previousMac: String,
    val mac: String,
)

/**
 * Cross-process, owner-only, HMAC-SHA256 hash-chained JSONL audit log for PassVault MCP actions.
 *
 * Stores strictly redacted metadata (timestamp, tokenId, tool name, vault handle, itemId, outcome).
 * Raw tokens and plaintext secrets are never written.
 */
class McpAuditStore(
    private val mcpDirectory: Path,
    private val crypto: CryptoEngine,
) {
    private val mutex = Mutex()
    private val auditFile: Path get() = mcpDirectory.resolve(AUDIT_FILE_NAME)
    private val keyFile: Path get() = mcpDirectory.resolve(KEY_FILE_NAME)
    private val json = Json { ignoreUnknownKeys = false }

    suspend fun append(record: McpAuditRecord) = withAuditLock {
        val key = loadOrCreateKey()
        try {
            val existing = readLinesUnlocked()
            val prevMac = existing.lastOrNull()?.mac ?: GENESIS_MAC
            val mac = computeMac(key, record, prevMac)
            val signed = SignedAuditLine(record, prevMac, mac)
            val line = json.encodeToString(SignedAuditLine.serializer(), signed) + "\n"
            withContext(Dispatchers.IO) {
                val bytes = line.encodeToByteArray()
                if (existing.size >= MAX_RETAINED_LINES || currentFileSize() + bytes.size > MAX_AUDIT_BYTES) {
                    val keptRecords = existing.takeLast(TRIMMED_RETAINED_LINES).map { it.record } + record
                    rewriteUnlocked(rechain(key, keptRecords))
                } else {
                    appendBytesUnlocked(bytes)
                }
            }
        } finally {
            key.fill(0)
        }
    }

    suspend fun recent(limit: Int = 50, tokenId: String? = null): List<McpAuditRecord> = withAuditLock {
        require(limit in 1..MAX_RETAINED_LINES) { "Audit limit out of range" }
        val records = readLinesUnlocked().map { it.record }
        val filtered = if (tokenId == null) records else records.filter { it.tokenId == tokenId }
        filtered.takeLast(limit).asReversed()
    }

    suspend fun verifyChain(): Boolean = withAuditLock {
        val key = loadOrCreateKey()
        try {
            val lines = readLinesUnlocked()
            var expectedPrev = GENESIS_MAC
            lines.all { entry ->
                val expectedMac = computeMac(key, entry.record, expectedPrev)
                val valid = entry.previousMac == expectedPrev && constantTimeHexEquals(entry.mac, expectedMac)
                expectedPrev = entry.mac
                valid
            }
        } finally {
            key.fill(0)
        }
    }

    private suspend fun <T> withAuditLock(block: suspend () -> T): T = mutex.withLock {
        val dir = withContext(Dispatchers.IO) { createOrHardenPrivateDesktopDirectory(mcpDirectory) }
        val lockPath = dir.resolve(LOCK_FILE_NAME)
        val (channel, lock) = withContext(Dispatchers.IO) {
            check(!Files.isSymbolicLink(lockPath)) { "MCP audit lock must not be a symlink" }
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

    private suspend fun loadOrCreateKey(): ByteArray {
        val existing = withContext(Dispatchers.IO) {
            if (!Files.exists(keyFile, LinkOption.NOFOLLOW_LINKS)) return@withContext null
            check(!Files.isSymbolicLink(keyFile) && Files.isRegularFile(keyFile, LinkOption.NOFOLLOW_LINKS)) {
                "MCP audit key must be a regular file"
            }
            Files.readAllBytes(keyFile).also { require(it.size == KEY_BYTES) { "Invalid MCP audit key length" } }
        }
        if (existing != null) return existing
        val generated = crypto.generateRandom(KEY_BYTES).getOrThrow()
        withContext(Dispatchers.IO) {
            val tmp = mcpDirectory.resolve("$KEY_FILE_NAME.tmp")
            try {
                Files.deleteIfExists(tmp)
                writeNewFile0600(tmp, generated)
                Files.move(tmp, keyFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                hardenFile0600(keyFile)
            } finally {
                runCatching { Files.deleteIfExists(tmp) }
            }
        }
        return generated
    }

    private suspend fun readLinesUnlocked(): List<SignedAuditLine> = withContext(Dispatchers.IO) {
        if (!Files.exists(auditFile, LinkOption.NOFOLLOW_LINKS)) return@withContext emptyList()
        check(!Files.isSymbolicLink(auditFile) && Files.isRegularFile(auditFile, LinkOption.NOFOLLOW_LINKS)) {
            "MCP audit file must be a regular file"
        }
        require(Files.size(auditFile) <= MAX_AUDIT_BYTES) { "MCP audit file exceeds size bound" }
        Files.readAllLines(auditFile, Charsets.UTF_8)
            .filter { it.isNotBlank() }
            .map { line -> json.decodeFromString(SignedAuditLine.serializer(), line) }
    }

    private fun currentFileSize(): Long =
        if (Files.exists(auditFile, LinkOption.NOFOLLOW_LINKS)) Files.size(auditFile) else 0L

    private fun appendBytesUnlocked(bytes: ByteArray) {
        check(!Files.isSymbolicLink(auditFile)) { "MCP audit file must not be a symlink" }
        FileChannel.open(
            auditFile,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND,
        ).use { channel ->
            hardenFile0600(auditFile)
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) channel.write(buf)
            channel.force(true)
        }
    }

    private fun rewriteUnlocked(entries: List<SignedAuditLine>) {
        val tmp = mcpDirectory.resolve("$AUDIT_FILE_NAME.tmp")
        try {
            Files.deleteIfExists(tmp)
            val body = entries.joinToString("\n", postfix = "\n") {
                json.encodeToString(SignedAuditLine.serializer(), it)
            }.encodeToByteArray()
            writeNewFile0600(tmp, body)
            Files.move(tmp, auditFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            hardenFile0600(auditFile)
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    private fun rechain(key: ByteArray, records: List<McpAuditRecord>): List<SignedAuditLine> {
        var prev = GENESIS_MAC
        return records.map { rec ->
            val mac = computeMac(key, rec, prev)
            SignedAuditLine(rec, prev, mac).also { prev = mac }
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

    private fun computeMac(key: ByteArray, record: McpAuditRecord, previousMac: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val payload = "$previousMac|${json.encodeToString(McpAuditRecord.serializer(), record)}"
        return mac.doFinal(payload.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun constantTimeHexEquals(left: String, right: String): Boolean {
        if (left.length != right.length) return false
        var diff = 0
        for (i in left.indices) diff = diff or (left[i].code xor right[i].code)
        return diff == 0
    }

    private fun hardenFile0600(path: Path) {
        Files.getFileAttributeView(path, PosixFileAttributeView::class.java)?.setPermissions(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )
    }

    private companion object {
        const val AUDIT_FILE_NAME = "mcp-audit.jsonl"
        const val KEY_FILE_NAME = "mcp-audit.key"
        const val LOCK_FILE_NAME = ".audit.lock"
        const val KEY_BYTES = 32
        const val MAX_RETAINED_LINES = 4_096
        const val TRIMMED_RETAINED_LINES = 2_048
        const val MAX_AUDIT_BYTES = 4 * 1024 * 1024
        const val GENESIS_MAC = "0000000000000000000000000000000000000000000000000000000000000000"
    }
}
