package com.passvault.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val CLI_MAIN = "com.passvault.cli.PassVaultCliMain"
private const val MCP_MAIN_CLASS = "com.passvault.core.mcp.PassVaultMcpMain"

/**
 * Cross-process E2E test verifying pure-terminal headless setup (`passvault-cli vault init` +
 * `passvault-cli mcp token create|list|revoke`) interoperates end-to-end with `passvault-mcp`.
 */
class HeadlessCliTokenProcessE2eTest {
    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    private val javaBin = Path.of(
        System.getProperty("java.home"), "bin", if (isWindows) "java.exe" else "java",
    ).toString()
    private val classpath: String
        get() = System.getProperty("passvault.test.classpath") ?: System.getProperty("java.class.path")
    private val json = Json { ignoreUnknownKeys = true }
    private val masterPw = "C0rrect-H0rse-B@ttery-St4ple!9"

    private fun cliCommand(vararg args: String): List<String> {
        val configured = System.getProperty("passvault.cli.bin")?.takeIf { it.isNotBlank() }
        return when {
            configured != null && isWindows && configured.endsWith(".bat", ignoreCase = true) ->
                listOf("cmd.exe", "/c", configured) + args
            configured != null -> listOf(configured) + args
            else -> listOf(javaBin, "-cp", classpath, CLI_MAIN) + args
        }
    }

    private fun mcpCommand(vararg args: String): List<String> {
        val configured = System.getProperty("passvault.mcp.bin")?.takeIf { it.isNotBlank() }
        return if (configured != null) {
            listOf(configured) + args
        } else {
            listOf(javaBin, "-cp", classpath, MCP_MAIN_CLASS) + args
        }
    }

    private data class ProcOut(val exitCode: Int, val stdout: String, val stderr: String)

    private fun runCli(vaultDir: Path, stdinText: String, vararg args: String): ProcOut {
        val proc = ProcessBuilder(cliCommand(*args))
            .apply { environment()["PASSVAULT_HOME"] = vaultDir.toString() }
            .start()
        proc.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
            if (stdinText.isNotEmpty()) writer.write(stdinText)
        }
        val stdout = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val stderr = proc.errorStream.bufferedReader(Charsets.UTF_8).readText()
        assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "CLI timed out: ${args.toList()}")
        return ProcOut(proc.exitValue(), stdout, stderr)
    }

    @Test
    fun headlessCliInitCreateMcpServeListAndRevokeEndToEnd() {
        val vaultDir = Files.createTempDirectory("pv-cli-e2e-vault").toRealPath()
        val envDir = Files.createTempDirectory("pv-cli-e2e-env").toRealPath()
        try {
            val bad = runCli(vaultDir, "", "vault", "init", "--password", masterPw)
            assertEquals(2, bad.exitCode)

            val init = runCli(vaultDir, "$masterPw\n", "vault", "init", "--password-stdin", "--json")
            assertEquals(0, init.exitCode, init.stdout + init.stderr)

            val envFile = envDir.resolve("bridge.env")
            val created = runCli(
                vaultDir,
                "$masterPw\n",
                "mcp", "token", "create",
                "--name", "Headless Bridge",
                "--ttl", "never",
                "--preset", "blind-use",
                "--output-env-file", envFile.toString(),
                "--password-stdin", "--json",
            )
            assertEquals(0, created.exitCode, created.stdout + created.stderr)
            assertFalse("pvm1_" in created.stdout)
            val tokenId = json.parseToJsonElement(created.stdout.trim())
                .jsonObject["data"]!!.jsonObject["tokenId"]!!.jsonPrimitive.content

            val envLine = Files.readString(envFile).trim()
            assertTrue(envLine.startsWith("PASSVAULT_MCP_TOKEN=pvm1_"))
            if (Files.getFileStore(envFile).supportsFileAttributeView("posix")) {
                assertEquals(
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(envFile),
                )
            }
            val rawToken = envLine.removePrefix("PASSVAULT_MCP_TOKEN=")
            verifyMcpHandshakeListAndRevoke(vaultDir, tokenId, rawToken)
        } finally {
            vaultDir.toFile().deleteRecursively()
            envDir.toFile().deleteRecursively()
        }
    }

    private fun verifyMcpHandshakeListAndRevoke(vaultDir: Path, tokenId: String, rawToken: String) {
        val mcp = ProcessBuilder(mcpCommand())
            .apply {
                environment()["PASSVAULT_HOME"] = vaultDir.toString()
                environment()["PASSVAULT_MCP_TOKEN"] = rawToken
            }
            .start()
        try {
            val stdin = BufferedWriter(OutputStreamWriter(mcp.outputStream, Charsets.UTF_8))
            val stdout = BufferedReader(InputStreamReader(mcp.inputStream, Charsets.UTF_8))
            val initResp = rpc(stdin, stdout, 1, "initialize", buildJsonObject { put("protocolVersion", "2025-11-25") })
            assertNotNull(initResp["result"])

            val infoResp = rpc(stdin, stdout, 2, "tools/call", buildJsonObject {
                put("name", "vault_info")
                put("arguments", buildJsonObject {})
            })
            assertNotNull(infoResp["result"])

            val listed = runCli(vaultDir, "$masterPw\n", "mcp", "token", "list", "--password-stdin", "--json")
            assertEquals(0, listed.exitCode, listed.stdout + listed.stderr)
            assertFalse("pvm1_" in listed.stdout)
            val rows = json.parseToJsonElement(listed.stdout.trim()).jsonObject["data"]!!.jsonArray
            val row = rows.first { it.jsonObject["tokenId"]!!.jsonPrimitive.content == tokenId }.jsonObject
            assertTrue(row["useCount"]!!.jsonPrimitive.long >= 1L)

            val revoked = runCli(
                vaultDir,
                "$masterPw\n",
                "mcp", "token", "revoke", "--id", tokenId, "--password-stdin", "--json",
            )
            assertEquals(0, revoked.exitCode, revoked.stdout + revoked.stderr)

            val rejected = rpc(stdin, stdout, 3, "tools/call", buildJsonObject {
                put("name", "vault_info")
                put("arguments", buildJsonObject {})
            })
            assertEquals(-32001, rejected["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
            stdin.close()
            assertTrue(mcp.waitFor(20, TimeUnit.SECONDS))
        } finally {
            mcp.destroyForcibly()
        }
    }

    private fun rpc(
        stdin: BufferedWriter,
        stdout: BufferedReader,
        id: Int,
        method: String,
        params: kotlinx.serialization.json.JsonObject,
    ): kotlinx.serialization.json.JsonObject {
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        stdin.write(req.toString())
        stdin.newLine()
        stdin.flush()
        return json.parseToJsonElement(assertNotNull(stdout.readLine())).jsonObject
    }
}
