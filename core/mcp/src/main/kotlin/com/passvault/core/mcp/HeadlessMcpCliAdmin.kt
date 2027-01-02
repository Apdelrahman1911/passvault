package com.passvault.core.mcp

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.repository.FolderRepositoryImpl
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.mcp.IssuedMcpToken
import com.passvault.core.domain.mcp.McpTokenSummary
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
import java.nio.file.Path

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
    private const val MAX_ERR_LEN = 200

    fun runVault(args: List<String>, json: Boolean, io: HeadlessCliIo = HeadlessCliIo()): Int = when {
        HeadlessCliSupport.hasForbiddenSecretFlag(args) ->
            emitError("secret_flag_forbidden", "Passwords and tokens are forbidden in CLI flags.", 2, json, io)
        args.firstOrNull() == "init" -> runVaultInit(args.drop(1), json, io)
        else ->
            emitError("usage", "Usage: passvault-cli vault init [--vault <h>] [--password-stdin] [--json]", 2, json, io)
    }

    fun runMcpToken(args: List<String>, json: Boolean, io: HeadlessCliIo = HeadlessCliIo()): Int = when {
        HeadlessCliSupport.hasForbiddenSecretFlag(args) ->
            emitError("secret_flag_forbidden", "Passwords and tokens are forbidden in CLI flags.", 2, json, io)
        args.firstOrNull() == "create" -> runTokenCreate(args.drop(1), json, io)
        args.firstOrNull() == "list" -> runTokenList(args.drop(1), json, io)
        args.firstOrNull() == "revoke" -> runTokenRevoke(args.drop(1), json, io)
        else ->
            emitError("usage", "Usage: passvault-cli mcp token <create|list|revoke> [options]", 2, json, io)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runVaultInit(args: List<String>, json: Boolean, io: HeadlessCliIo): Int {
        val parsed = HeadlessCliSupport.parseFlags(
            args,
            valueFlags = setOf("--vault"),
            boolFlags = setOf("--password-stdin"),
        )
        val handle = parsed?.let { HeadlessCliSupport.validateHandle(it.values["--vault"] ?: LEGACY_VAULT_HANDLE) }
        return if (parsed == null || handle == null) {
            emitError("usage", "Invalid options for vault init.", 2, json, io)
        } else {
            val passwordChars = HeadlessCliSupport.readPassword("--password-stdin" in parsed.booleans, true, io)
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
                    executeVaultInit(HeadlessCliSupport.resolveBaseDirectory(io.env), handle, passwordChars, json, io)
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
        val spec = HeadlessCliSupport.parseCreateSpec(args)
        return if (spec == null) {
            emitError("usage", "Invalid options for mcp token create.", 2, json, io)
        } else {
            val passwordChars = HeadlessCliSupport.readPassword(spec.passwordStdin, false, io)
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
                    executeTokenCreate(HeadlessCliSupport.resolveBaseDirectory(io.env), spec, passwordChars, json, io)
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
            val destPath = HeadlessCliSupport.writeTokenEnvFile(envFile, baseDir, issued, spec.overwrite)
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
        val parsed = HeadlessCliSupport.parseFlags(
            args,
            valueFlags = setOf("--vault"),
            boolFlags = setOf("--password-stdin"),
        )
        val handle = parsed?.let { HeadlessCliSupport.validateHandle(it.values["--vault"] ?: LEGACY_VAULT_HANDLE) }
        return if (parsed == null || handle == null) {
            emitError("usage", "Invalid options for mcp token list.", 2, json, io)
        } else {
            val passwordChars = HeadlessCliSupport.readPassword("--password-stdin" in parsed.booleans, false, io)
            if (passwordChars == null) {
                emitError("password_required", "Master password required.", 2, json, io)
            } else {
                try {
                    executeTokenList(HeadlessCliSupport.resolveBaseDirectory(io.env), handle, passwordChars, json, io)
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
        val spec = HeadlessCliSupport.parseRevokeSpec(args)
        return if (spec == null) {
            emitError("usage", "Specify exactly one of --id <tokenId> or --all.", 2, json, io)
        } else {
            val passwordChars = HeadlessCliSupport.readPassword(spec.passwordStdin, false, io)
            if (passwordChars == null) {
                emitError("password_required", "Master password required.", 2, json, io)
            } else {
                try {
                    val base = HeadlessCliSupport.resolveBaseDirectory(io.env)
                    withUnlockedVault(base, spec.vaultHandle, passwordChars) { rt, db, _ ->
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
