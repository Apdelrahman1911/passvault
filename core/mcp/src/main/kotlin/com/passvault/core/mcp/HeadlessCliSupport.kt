package com.passvault.core.mcp

import com.passvault.core.domain.mcp.IssuedMcpToken
import com.passvault.core.domain.mcp.McpPermissionPreset
import com.passvault.core.domain.mcp.McpTokenTtl
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

internal data class ParsedCliFlags(
    val values: Map<String, String>,
    val booleans: Set<String>,
)

internal data class TokenCreateSpec(
    val name: String,
    val ttl: McpTokenTtl,
    val preset: McpPermissionPreset,
    val vaultHandle: String,
    val folderId: String?,
    val outputEnvFile: String?,
    val overwrite: Boolean,
    val passwordStdin: Boolean,
)

internal data class TokenRevokeSpec(
    val tokenId: String?,
    val revokeAll: Boolean,
    val vaultHandle: String,
    val passwordStdin: Boolean,
)

/** Flag parsing, secret-free password prompting, and atomic 0600 env-file I/O for headless CLI admin. */
internal object HeadlessCliSupport {
    private const val HOME_OVERRIDE_ENV = "PASSVAULT_HOME"
    private const val MAX_PASSWORD_BYTES = 1024
    private const val WIPE_CHUNK_BYTES = 4096
    private val HANDLE_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val FORBIDDEN_FLAGS = setOf("--password", "-p", "--token", "-t")
    private val FORBIDDEN_PREFIXES = listOf("--password=", "--token=", "-p=", "-t=")

    fun hasForbiddenSecretFlag(args: List<String>): Boolean = args.any { arg ->
        arg in FORBIDDEN_FLAGS || FORBIDDEN_PREFIXES.any(arg::startsWith)
    }

    fun validateHandle(handle: String): String? = handle.takeIf { HANDLE_PATTERN.matches(it) }

    fun resolveBaseDirectory(env: Map<String, String>): Path =
        env[HOME_OVERRIDE_ENV]?.takeIf { it.isNotBlank() }?.let(Path::of)
            ?: HeadlessVaultRuntime.defaultPassVaultDirectory()

    fun parseCreateSpec(args: List<String>): TokenCreateSpec? {
        val parsed = parseFlags(
            args,
            valueFlags = setOf("--name", "--ttl", "--preset", "--vault", "--folder", "--output-env-file"),
            boolFlags = setOf("--overwrite", "--password-stdin"),
        )
        val name = parsed?.values?.get("--name")?.trim()?.takeIf { it.isNotEmpty() }
        val ttl = parsed?.let { parseTtl(it.values["--ttl"] ?: "24h") }
        val preset = parsed?.let { parsePreset(it.values["--preset"] ?: "blind-use") }
        val handle = parsed?.let { validateHandle(it.values["--vault"] ?: LEGACY_VAULT_HANDLE) }
        val allPresent = listOf(parsed, name, ttl, preset, handle).all { it != null }
        return if (allPresent) {
            val validParsed = requireNotNull(parsed)
            TokenCreateSpec(
                name = requireNotNull(name),
                ttl = requireNotNull(ttl),
                preset = requireNotNull(preset),
                vaultHandle = requireNotNull(handle),
                folderId = validParsed.values["--folder"]?.trim()?.takeIf { it.isNotEmpty() },
                outputEnvFile = validParsed.values["--output-env-file"]?.trim()?.takeIf { it.isNotEmpty() },
                overwrite = "--overwrite" in validParsed.booleans,
                passwordStdin = "--password-stdin" in validParsed.booleans,
            )
        } else {
            null
        }
    }

    fun parseRevokeSpec(args: List<String>): TokenRevokeSpec? {
        val parsed = parseFlags(
            args,
            valueFlags = setOf("--id", "--vault"),
            boolFlags = setOf("--all", "--password-stdin"),
        )
        val tokenId = parsed?.values?.get("--id")?.trim()?.takeIf { it.isNotEmpty() }
        val revokeAll = parsed != null && "--all" in parsed.booleans
        val handle = parsed?.let { validateHandle(it.values["--vault"] ?: LEGACY_VAULT_HANDLE) }
        val validTarget = (tokenId != null) != revokeAll
        return if (parsed != null && handle != null && validTarget) {
            TokenRevokeSpec(tokenId, revokeAll, handle, "--password-stdin" in parsed.booleans)
        } else {
            null
        }
    }

    fun parseFlags(
        args: List<String>,
        valueFlags: Set<String>,
        boolFlags: Set<String>,
    ): ParsedCliFlags? {
        val values = LinkedHashMap<String, String>()
        val booleans = LinkedHashSet<String>()
        var i = 0
        var valid = true
        while (i < args.size && valid) {
            val token = args[i]
            when {
                token in boolFlags -> {
                    booleans.add(token)
                    i++
                }
                token in valueFlags && i + 1 < args.size && token !in values -> {
                    values[token] = args[i + 1]
                    i += 2
                }
                else -> valid = false
            }
        }
        return if (valid) ParsedCliFlags(values, booleans) else null
    }

    fun readPassword(fromStdin: Boolean, confirm: Boolean, io: HeadlessCliIo): CharArray? =
        if (fromStdin) readPasswordFromStdin(io.input) else readPasswordFromTty(confirm, io.ttyPasswordReader)

    @Suppress("TooGenericExceptionCaught")
    fun writeTokenEnvFile(
        rawPath: String,
        baseDir: Path,
        issued: IssuedMcpToken,
        overwrite: Boolean,
    ): Path {
        val target = validateEnvFileTarget(rawPath, baseDir, overwrite)
        val parent = requireNotNull(target.parent)
        Files.createDirectories(parent)
        val realParent = parent.toRealPath()
        val realBase = baseDir.toAbsolutePath().normalize()
        require(!realParent.startsWith(realBase)) { "Env file directory resolves inside PassVault storage directory" }
        require(realParent == parent) { "Env file parent directory resolves through a symbolic link" }

        val tmp = parent.resolve(".${target.fileName}.pvenv-${UUID.randomUUID()}.tmp")
        val tokenChars = issued.bearerToken.expose()
        val prefix = "${McpClientConfigGenerator.TOKEN_ENV_NAME}=".toByteArray(Charsets.UTF_8)
        val tokenBytes = Charsets.UTF_8.encode(CharBuffer.wrap(tokenChars))
        val payload = ByteArray(prefix.size + tokenBytes.remaining() + 1)
        try {
            System.arraycopy(prefix, 0, payload, 0, prefix.size)
            tokenBytes.get(payload, prefix.size, tokenBytes.remaining())
            payload[payload.lastIndex] = '\n'.code.toByte()
            writeOwnerOnlyAtomically(tmp, target, payload, overwrite)
            return target
        } catch (err: Exception) {
            wipeAndDelete(tmp)
            throw err
        } finally {
            tokenChars.fill('\u0000')
            if (tokenBytes.hasArray()) tokenBytes.array().fill(0)
            payload.fill(0)
        }
    }

    private fun parseTtl(raw: String): McpTokenTtl? = when (raw.lowercase()) {
        "15m" -> McpTokenTtl.FIFTEEN_MINUTES
        "1h" -> McpTokenTtl.ONE_HOUR
        "24h" -> McpTokenTtl.TWENTY_FOUR_HOURS
        "7d" -> McpTokenTtl.SEVEN_DAYS
        "30d" -> McpTokenTtl.THIRTY_DAYS
        "never" -> McpTokenTtl.NEVER
        else -> null
    }

    private fun parsePreset(raw: String): McpPermissionPreset? = when (raw.lowercase()) {
        "blind-use", "blind_use_only" -> McpPermissionPreset.BLIND_USE_ONLY
        "read-use", "read_and_use" -> McpPermissionPreset.READ_AND_USE
        "read-write", "read_create_edit" -> McpPermissionPreset.READ_CREATE_EDIT
        "full-control", "full_control" -> McpPermissionPreset.FULL_CONTROL
        else -> null
    }

    private fun readPasswordFromTty(confirm: Boolean, reader: ((String) -> CharArray?)?): CharArray? {
        val first = reader?.invoke("Master password: ")
        return when {
            first == null -> null
            first.isEmpty() -> {
                first.fill('\u0000')
                null
            }
            !confirm -> first
            else -> confirmTtyPassword(first, reader)
        }
    }

    private fun confirmTtyPassword(first: CharArray, reader: (String) -> CharArray?): CharArray? {
        val second = reader("Confirm master password: ")
        val matched = second != null && constantTimeEquals(first, second)
        second?.fill('\u0000')
        return if (matched) {
            first
        } else {
            first.fill('\u0000')
            null
        }
    }

    private fun readPasswordFromStdin(input: InputStream): CharArray? {
        val raw = ByteArray(MAX_PASSWORD_BYTES + 1)
        var count = 0
        return try {
            while (count < raw.size) {
                val b = input.read()
                if (b < 0 || b == '\n'.code) break
                if (b != '\r'.code) raw[count++] = b.toByte()
            }
            if (count in 1..MAX_PASSWORD_BYTES) decodeUtf8Chars(raw, count) else null
        } finally {
            raw.fill(0)
        }
    }

    private fun decodeUtf8Chars(raw: ByteArray, length: Int): CharArray? {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val charBuf: CharBuffer? = runCatching { decoder.decode(ByteBuffer.wrap(raw, 0, length)) }.getOrNull()
        return charBuf?.let { buf ->
            val result = CharArray(buf.remaining())
            buf.get(result)
            if (buf.hasArray()) buf.array().fill('\u0000')
            result
        }
    }

    private fun constantTimeEquals(a: CharArray, b: CharArray): Boolean {
        var diff = a.size xor b.size
        val len = minOf(a.size, b.size)
        for (i in 0 until len) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    private fun validateEnvFileTarget(rawPath: String, baseDir: Path, overwrite: Boolean): Path {
        val parsed = Path.of(rawPath)
        require(parsed.isAbsolute) { "Env file path must be absolute" }
        require(parsed.none { it.toString() == ".." }) { "Env file path must not contain '..'" }
        val normalized = parsed.normalize()
        val normalizedBase = baseDir.toAbsolutePath().normalize()
        require(!normalized.startsWith(normalizedBase)) {
            "Env file path cannot be inside the PassVault storage directory"
        }
        rejectSymlinksInHierarchy(normalized)
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            require(!Files.isSymbolicLink(normalized)) { "Env file target must not be a symbolic link" }
            require(Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
                "Env file target must be a regular file"
            }
            require(overwrite) { "Env file already exists; pass --overwrite to replace it" }
        }
        return normalized
    }

    private fun rejectSymlinksInHierarchy(path: Path) {
        var current: Path? = path
        while (current != null) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                require(!Files.isSymbolicLink(current)) { "Path contains a symbolic link: $current" }
            }
            current = current.parent
        }
    }

    private fun writeOwnerOnlyAtomically(tmp: Path, target: Path, payload: ByteArray, overwrite: Boolean) {
        val opts = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        val ch = if (Files.getFileStore(tmp.parent).supportsFileAttributeView("posix")) {
            val attrs = PosixFilePermissions.asFileAttribute(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
            FileChannel.open(tmp, opts, attrs)
        } else {
            val opened = FileChannel.open(tmp, opts)
            hardenWindowsOwnerOnlyAcl(tmp)
            opened
        }
        ch.use { channel ->
            val buf = ByteBuffer.wrap(payload)
            while (buf.hasRemaining()) channel.write(buf)
            channel.force(true)
        }
        val moveOpts = if (overwrite) {
            arrayOf(StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } else {
            arrayOf(StandardCopyOption.ATOMIC_MOVE)
        }
        Files.move(tmp, target, *moveOpts)
        hardenOwnerOnly(target)
    }

    private fun hardenOwnerOnly(path: Path) {
        val posix = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
        if (posix != null) {
            posix.setPermissions(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        } else {
            hardenWindowsOwnerOnlyAcl(path)
        }
    }

    private fun hardenWindowsOwnerOnlyAcl(path: Path) {
        val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java) ?: return
        val entry = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(aclView.owner)
            .setPermissions(AclEntryPermission.entries.toSet())
            .build()
        aclView.acl = listOf(entry)
    }

    private fun wipeAndDelete(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        runCatching {
            val size = Files.size(path)
            if (size > 0L) {
                val zeros = ByteArray(WIPE_CHUNK_BYTES)
                FileChannel.open(path, StandardOpenOption.WRITE).use { ch ->
                    var rem = size
                    while (rem > 0L) {
                        val n = minOf(rem, zeros.size.toLong()).toInt()
                        val buf = ByteBuffer.wrap(zeros, 0, n)
                        while (buf.hasRemaining()) ch.write(buf)
                        rem -= n.toLong()
                    }
                    ch.force(true)
                }
            }
        }
        runCatching { Files.deleteIfExists(path) }
    }
}
