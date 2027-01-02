package com.passvault.core.mcp

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.repository.FolderRepositoryImpl
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.mcp.IssuedMcpToken
import com.passvault.core.domain.mcp.McpPermissionPreset
import com.passvault.core.domain.mcp.McpTokenSummary
import com.passvault.core.domain.mcp.McpTokenTtl
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.LockReason
import com.passvault.desktop.security.createOrHardenPrivateDesktopDirectory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.InputStream
import java.io.PrintStream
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

/** I/O and environment bindings for headless CLI administration commands. */
class HeadlessCliIo(
    val env: Map<String, String> = System.getenv(),
    val input: InputStream = System.`in`,
    val output: PrintStream = System.out,
    val errors: PrintStream = System.err,
    val ttyPasswordReader: ((String) -> CharArray?)? = defaultTtyPasswordReader(),
) {
    companion object {
        internal fun defaultTtyPasswordReader(): ((String) -> CharArray?)? {
            val console = System.console() ?: return null
            return { prompt -> console.readPassword("%s", prompt) }
        }
    }
}

/**
 * Headless terminal administration commands for `passvault-cli`:
 * - `passvault-cli vault init [--vault <handle>] [--password-stdin] [--json]`
 * - `passvault-cli mcp token create --name <name> [--ttl ...] [--preset ...] [--vault ...]
 *     [--folder ...] [--output-env-file <path>] [--overwrite] [--password-stdin] [--json]`
 * - `passvault-cli mcp token list [--vault <handle>] [--password-stdin] [--json]`
 * - `passvault-cli mcp token revoke (--id <id> | --all) [--vault <handle>] [--password-stdin] [--json]`
 *
 * Master passwords and MCP tokens are never accepted on CLI flags; passwords arrive only via
 * hidden TTY prompt or `--password-stdin`, and all secret buffers are zeroized in `finally`.
 */
object HeadlessMcpCliAdmin {
    private const val HOME_OVERRIDE_ENV = "PASSVAULT_HOME"
    private const val MAX_PASSWORD_BYTES = 1024
    private const val WIPE_CHUNK_BYTES = 4096
    private const val MAX_ERR_LEN = 200
    private val HANDLE_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val FORBIDDEN_SECRET_FLAGS = setOf("--password", "-p", "--token", "-t")

    fun runVault(args: List<String>, json: Boolean, io: HeadlessCliIo = HeadlessCliIo()): Int = when {
        hasForbiddenSecretFlag(args) ->
            emitError("secret_flag_forbidden", "Passwords and tokens are forbidden in CLI flags.", 2, json, io)
        args.firstOrNull() == "init" -> runVaultInit(args.drop(1), json, io)
        else ->
            emitError("usage", "Usage: passvault-cli vault init [--vault <h>] [--password-stdin] [--json]", 2, json, io)
    }

    fun runMcpToken(args: List<String>, json: Boolean, io: HeadlessCliIo = HeadlessCliIo()): Int = when {
        hasForbiddenSecretFlag(args) ->
            emitError("secret_flag_forbidden", "Passwords and tokens are forbidden in CLI flags.", 2, json, io)
        args.firstOrNull() == "create" -> runTokenCreate(args.drop(1), json, io)
        args.firstOrNull() == "list" -> runTokenList(args.drop(1), json, io)
        args.firstOrNull() == "revoke" -> runTokenRevoke(args.drop(1), json, io)
        else ->
            emitError("usage", "Usage: passvault-cli mcp token <create|list|revoke> [options]", 2, json, io)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runVaultInit(args: List<String>, json: Boolean, io: HeadlessCliIo): Int {
        val parsed = parseFlags(args, valueFlags = setOf("--vault"), boolFlags = setOf("--password-stdin"))
        val handle = parsed?.let { validateHandle(it.values["--vault"] ?: LEGACY_VAULT_HANDLE) }
        return if (parsed == null || handle == null) {
            emitError("usage", "Invalid options for vault init.", 2, json, io)
        } else {
            val passwordChars = readPassword("--password-stdin" in parsed.booleans, confirm = true, io = io)
            if (passwordChars == null) {
                emitError(
                    "password_required",
                    "Could not read matching master password (use interactive TTY or --password-stdin).",
                    2,
                    json,
                    io,
                )
            } else {
                try {
                    executeVaultInit(resolveBaseDirectory(io.env), handle, passwordChars, json, io)
                } catch (err: IllegalArgumentException) {
                    emitError("invalid_argument", sanitizeMessage(err.message), 1, json, io)
                } catch (_: Exception) {
                    emitError("vault_error", "Failed to initialize PassVault vault.", 1, json, io)
                } finally {
                    passwordChars.fill('\u0000')
                }
            }
        }
    }

    private fun executeVaultInit(
        baseDir: Path,
        handle: String,
        passwordChars: CharArray,
        json: Boolean,
        io: HeadlessCliIo,
    ): Int {
        val hardenedDir = createOrHardenPrivateDesktopDirectory(baseDir)
        val crypto = DesktopCryptoEngine()
        val runtime = HeadlessVaultRuntime(baseDirectory = hardenedDir, crypto = crypto)
        return runBlocking {
            try {
                val db = runtime.openBootstrap(handle, allowCreate = true).database()
                val repo = VaultRepositoryImpl(db.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
                if (repo.exists().getOrThrow()) {
                    emitError("vault_exists", "Vault '$handle' already exists.", 1, json, io)
                } else {
                    createVaultLocked(repo, passwordChars)
                    val payload = buildJsonObject {
                        put("vault", handle)
                        put("directory", hardenedDir.toAbsolutePath().normalize().toString())
                        put("created", true)
                    }
                    emitSuccess(payload, "Initialized PassVault vault '$handle' in $hardenedDir", json, io)
                }
            } finally {
                runtime.closeAllBootstraps()
                runtime.close()
            }
        }
    }

    private suspend fun createVaultLocked(repo: VaultRepositoryImpl, passwordChars: CharArray) {
        val sensitive = SensitiveText.from(passwordChars)
        try {
            repo.create(sensitive).getOrThrow()
            repo.lock(LockReason.Manual)
        } finally {
            sensitive.clear()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runTokenCreate(args: List<String>, json: Boolean, io: HeadlessCliIo): Int {
        val spec = parseCreateSpec(args)
        return if (spec == null) {
            emitError("usage", "Invalid options for mcp token create.", 2, json, io)
        } else {
            val passwordChars = readPassword(spec.passwordStdin, confirm = false, io = io)
            if (passwordChars == null) {
                emitError(
                    "password_required",
                    "Interactive TTY required for password prompt; pass --password-stdin for non-interactive use.",
                    2,
                    json,
                    io,
                )
            } else {
                try {
                    executeTokenCreate(resolveBaseDirectory(io.env), spec, passwordChars, json, io)
                } catch (err: IllegalArgumentException) {
                    emitError("invalid_argument", sanitizeMessage(err.message), 1, json, io)
                } catch (_: IllegalStateException) {
                    emitError("auth_failed", "Master password verification failed or vault unavailable.", 1, json, io)
                } catch (_: Exception) {
                    emitError("token_error", "Failed to create MCP token.", 1, json, io)
                } finally {
                    passwordChars.fill('\u0000')
                }
            }
        }
    }

    private fun executeTokenCreate(
        baseDir: Path,
        spec: TokenCreateSpec,
        passwordChars: CharArray,
        json: Boolean,
        io: HeadlessCliIo,
    ): Int = withUnlockedVault(baseDir, spec.vaultHandle, passwordChars) { runtime, db, vek ->
        if (spec.folderId != null) {
            val session = EphemeralVaultSession(vek)
            val folders = FolderRepositoryImpl(db.folderDao(), runtime.crypto, session).getAll().getOrThrow()
            require(folders.any { it.id.value == spec.folderId }) { "Unknown folderId: ${spec.folderId}" }
        }
        val target = VaultTokenTarget(spec.vaultHandle, db, vek)
        val issued = runtime.tokenService.issueToken(
            name = spec.name,
            ttl = spec.ttl,
            preset = spec.preset,
            targets = listOf(target),
            folderId = spec.folderId,
        )
        try {
            deliverIssuedToken(baseDir, spec, issued, json, io)
        } finally {
            issued.close()
        }
    }

    private fun deliverIssuedToken(
        baseDir: Path,
        spec: TokenCreateSpec,
        issued: IssuedMcpToken,
        json: Boolean,
        io: HeadlessCliIo,
    ): Int {
        val summary = issued.summary
        val envFile = spec.outputEnvFile
        return if (envFile != null) {
            val destPath = writeTokenEnvFile(envFile, baseDir, issued, spec.overwrite)
            val payload = summaryToJson(summary, extraKey = "outputEnvFile", extraValue = destPath.toString())
            val text = "Created MCP token '${summary.name}' (${summary.tokenId}) and wrote 0600 env file: $destPath"
            emitSuccess(payload, text, json, io)
        } else {
            emitRawTokenOnce(summary, issued, json, io)
        }
    }

    private fun emitRawTokenOnce(
        summary: McpTokenSummary,
        issued: IssuedMcpToken,
        json: Boolean,
        io: HeadlessCliIo,
    ): Int {
        val tokenChars = issued.bearerToken.expose()
        return try {
            if (json) {
                val payload = summaryToJson(summary, extraKey = "token", extraValue = String(tokenChars))
                emitSuccess(payload, "", true, io)
            } else {
                io.errors.println(
                    "Created MCP token '${summary.name}' (id=${summary.tokenId}, preset=${summary.preset.name})",
                )
                io.output.println(tokenChars)
                0
            }
        } finally {
            tokenChars.fill('\u0000')
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runTokenList(args: List<String>, json: Boolean, io: HeadlessCliIo): Int {
        val parsed = parseFlags(args, valueFlags = setOf("--vault"), boolFlags = setOf("--password-stdin"))
        val handle = parsed?.let { validateHandle(it.values["--vault"] ?: LEGACY_VAULT_HANDLE) }
        return if (parsed == null || handle == null) {
            emitError("usage", "Invalid options for mcp token list.", 2, json, io)
        } else {
            val passwordChars = readPassword("--password-stdin" in parsed.booleans, confirm = false, io = io)
            if (passwordChars == null) {
                emitError("password_required", "Master password required.", 2, json, io)
            } else {
                try {
                    executeTokenList(resolveBaseDirectory(io.env), handle, passwordChars, json, io)
                } catch (_: IllegalStateException) {
                    emitError("auth_failed", "Master password verification failed or vault unavailable.", 1, json, io)
                } catch (_: Exception) {
                    emitError("token_error", "Failed to list MCP tokens.", 1, json, io)
                } finally {
                    passwordChars.fill('\u0000')
                }
            }
        }
    }

    private fun executeTokenList(
        baseDir: Path,
        handle: String,
        passwordChars: CharArray,
        json: Boolean,
        io: HeadlessCliIo,
    ): Int = withUnlockedVault(baseDir, handle, passwordChars) { runtime, db, vek ->
        val tokens = runtime.tokenService.listTokens(db, vek)
        val payload = buildJsonArray { tokens.forEach { add(summaryToJson(it)) } }
        val plain = if (tokens.isEmpty()) {
            "No MCP tokens issued for vault '$handle'."
        } else {
            tokens.joinToString("\n") { token ->
                val exp = token.expiresAt?.toString() ?: "never"
                "${token.tokenId}\t${token.name}\t${token.preset.name}\texpires=$exp\tuses=${token.useCount}"
            }
        }
        emitSuccess(payload, plain, json, io)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runTokenRevoke(args: List<String>, json: Boolean, io: HeadlessCliIo): Int {
        val spec = parseRevokeSpec(args)
        return if (spec == null) {
            emitError("usage", "Specify exactly one of --id <tokenId> or --all.", 2, json, io)
        } else {
            val passwordChars = readPassword(spec.passwordStdin, confirm = false, io = io)
            if (passwordChars == null) {
                emitError("password_required", "Master password required.", 2, json, io)
            } else {
                try {
                    withUnlockedVault(resolveBaseDirectory(io.env), spec.vaultHandle, passwordChars) { rt, db, _ ->
                        executeRevoke(rt, db, spec, json, io)
                    }
                } catch (_: IllegalStateException) {
                    emitError("auth_failed", "Master password verification failed or vault unavailable.", 1, json, io)
                } catch (_: Exception) {
                    emitError("token_error", "Failed to revoke MCP token.", 1, json, io)
                } finally {
                    passwordChars.fill('\u0000')
                }
            }
        }
    }

    private suspend fun executeRevoke(
        runtime: HeadlessVaultRuntime,
        db: VaultDatabase,
        spec: TokenRevokeSpec,
        json: Boolean,
        io: HeadlessCliIo,
    ): Int = if (spec.revokeAll) {
        runtime.tokenService.revokeAllTokens(db, spec.vaultHandle)
        val payload = buildJsonObject { put("vault", spec.vaultHandle); put("revokedAll", true) }
        emitSuccess(payload, "Revoked all MCP tokens for vault '${spec.vaultHandle}'.", json, io)
    } else {
        val id = requireNotNull(spec.tokenId)
        val removed = runtime.tokenService.revokeToken(db, id, spec.vaultHandle)
        if (!removed) {
            emitError("not_found", "MCP token '$id' not found in vault '${spec.vaultHandle}'.", 1, json, io)
        } else {
            val payload = buildJsonObject { put("vault", spec.vaultHandle); put("tokenId", id); put("revoked", true) }
            emitSuccess(payload, "Revoked MCP token '$id'.", json, io)
        }
    }

    private fun <T> withUnlockedVault(
        baseDir: Path,
        handle: String,
        passwordChars: CharArray,
        block: suspend (HeadlessVaultRuntime, VaultDatabase, ByteArray) -> T,
    ): T {
        val crypto = DesktopCryptoEngine()
        val runtime = HeadlessVaultRuntime(baseDirectory = baseDir, crypto = crypto)
        return runBlocking {
            try {
                val db = runtime.openBootstrap(handle, allowCreate = false).database()
                val repo = VaultRepositoryImpl(db.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
                val vek = unlockAndCopyVek(repo, passwordChars)
                try {
                    block(runtime, db, vek)
                } finally {
                    vek.fill(0)
                }
            } finally {
                runtime.closeAllBootstraps()
                runtime.close()
            }
        }
    }

    private suspend fun unlockAndCopyVek(repo: VaultRepositoryImpl, passwordChars: CharArray): ByteArray {
        val sensitive = SensitiveText.from(passwordChars)
        return try {
            val unlocked = repo.unlock(sensitive)
            check(unlocked.isSuccess) { "Master password verification failed" }
            repo.withUnlockedSession { it.copyOf() }
        } finally {
            sensitive.clear()
            runCatching { repo.lock(LockReason.Manual) }
        }
    }

    private data class ParsedFlags(
        val values: Map<String, String>,
        val booleans: Set<String>,
    )

    private data class TokenCreateSpec(
        val name: String,
        val ttl: McpTokenTtl,
        val preset: McpPermissionPreset,
        val vaultHandle: String,
        val folderId: String?,
        val outputEnvFile: String?,
        val overwrite: Boolean,
        val passwordStdin: Boolean,
    )

    private data class TokenRevokeSpec(
        val tokenId: String?,
        val revokeAll: Boolean,
        val vaultHandle: String,
        val passwordStdin: Boolean,
    )

    private fun parseCreateSpec(args: List<String>): TokenCreateSpec? {
        val parsed = parseFlags(
            args,
            valueFlags = setOf("--name", "--ttl", "--preset", "--vault", "--folder", "--output-env-file"),
            boolFlags = setOf("--overwrite", "--password-stdin"),
        )
        val name = parsed?.values?.get("--name")?.trim()?.takeIf { it.isNotEmpty() }
        val ttl = parsed?.let { parseTtl(it.values["--ttl"] ?: "24h") }
        val preset = parsed?.let { parsePreset(it.values["--preset"] ?: "blind-use") }
        val handle = parsed?.let { validateHandle(it.values["--vault"] ?: LEGACY_VAULT_HANDLE) }
        return if (parsed != null && name != null && ttl != null && preset != null && handle != null) {
            TokenCreateSpec(
                name = name,
                ttl = ttl,
                preset = preset,
                vaultHandle = handle,
                folderId = parsed.values["--folder"]?.trim()?.takeIf { it.isNotEmpty() },
                outputEnvFile = parsed.values["--output-env-file"]?.trim()?.takeIf { it.isNotEmpty() },
                overwrite = "--overwrite" in parsed.booleans,
                passwordStdin = "--password-stdin" in parsed.booleans,
            )
        } else {
            null
        }
    }

    private fun parseRevokeSpec(args: List<String>): TokenRevokeSpec? {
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

    private fun parseFlags(
        args: List<String>,
        valueFlags: Set<String>,
        boolFlags: Set<String>,
    ): ParsedFlags? {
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
        return if (valid) ParsedFlags(values, booleans) else null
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

    private fun hasForbiddenSecretFlag(args: List<String>): Boolean = args.any { arg ->
        arg in FORBIDDEN_SECRET_FLAGS ||
            arg.startsWith("--password=") ||
            arg.startsWith("--token=") ||
            arg.startsWith("-p=") ||
            arg.startsWith("-t=")
    }

    private fun validateHandle(handle: String): String? =
        handle.takeIf { HANDLE_PATTERN.matches(it) }

    private fun resolveBaseDirectory(env: Map<String, String>): Path =
        env[HOME_OVERRIDE_ENV]?.takeIf { it.isNotBlank() }?.let(Path::of)
            ?: HeadlessVaultRuntime.defaultPassVaultDirectory()

    private fun readPassword(fromStdin: Boolean, confirm: Boolean, io: HeadlessCliIo): CharArray? =
        if (fromStdin) readPasswordFromStdin(io.input) else readPasswordFromTty(confirm, io.ttyPasswordReader)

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

    @Suppress("TooGenericExceptionCaught")
    private fun writeTokenEnvFile(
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

    private fun summaryToJson(
        summary: McpTokenSummary,
        extraKey: String? = null,
        extraValue: String? = null,
    ): JsonObject = buildJsonObject {
        put("tokenId", summary.tokenId)
        put("name", summary.name)
        put("preset", summary.preset.name)
        put("vaultHandles", buildJsonArray { summary.vaultHandles.forEach { add(JsonPrimitive(it)) } })
        if (summary.folderId != null) put("folderId", summary.folderId) else put("folderId", JsonNull)
        put("createdAt", summary.createdAt)
        if (summary.expiresAt != null) put("expiresAt", summary.expiresAt) else put("expiresAt", JsonNull)
        if (summary.lastUsedAt != null) put("lastUsedAt", summary.lastUsedAt) else put("lastUsedAt", JsonNull)
        put("useCount", summary.useCount)
        put("isExpired", summary.isExpired)
        put("isLocked", summary.isLocked)
        if (extraKey != null && extraValue != null) put(extraKey, extraValue)
    }

    private fun emitSuccess(data: JsonElement, plainText: String, json: Boolean, io: HeadlessCliIo): Int {
        if (json) {
            io.output.println(buildJsonObject { put("version", 1); put("ok", true); put("data", data) })
        } else if (plainText.isNotEmpty()) {
            io.output.println(plainText)
        }
        return 0
    }

    private fun emitError(
        code: String,
        message: String,
        status: Int,
        json: Boolean,
        io: HeadlessCliIo,
    ): Int {
        if (json) {
            io.output.println(
                buildJsonObject {
                    put("version", 1)
                    put("ok", false)
                    put("error", buildJsonObject { put("code", code); put("message", message) })
                },
            )
        } else {
            io.errors.println(message)
        }
        return status
    }

    private fun sanitizeMessage(message: String?): String =
        message?.takeIf { it.isNotBlank() && "pvm1_" !in it }?.take(MAX_ERR_LEN) ?: "Invalid argument"
}
