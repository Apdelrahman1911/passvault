package com.passvault.cli

import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.database.entity.VaultMetadataEntity
import com.passvault.core.domain.mcp.McpPermissionPreset
import com.passvault.core.domain.mcp.McpTokenTtl
import com.passvault.core.mcp.HeadlessVaultRuntime
import com.passvault.core.mcp.McpClientConfigGenerator
import com.passvault.core.mcp.VaultTokenTarget
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val MCP_MAIN = "com.passvault.core.mcp.PassVaultMcpMain"
private const val LEGACY_HANDLE = "legacy"

/**
 * Real cross-process E2E verification launching `PassVaultMcpMain` as an external JVM child
 * process with ZERO Desktop GUI running and talking MCP JSON-RPC 2.0 over stdio.
 */
class HeadlessMcpProcessE2eTest {
    private val exeExt = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) ".exe" else ""
    private val javaBin = Path.of(System.getProperty("java.home"), "bin", "java$exeExt").toString()
    private val classpath: String
        get() = System.getProperty("passvault.test.classpath") ?: System.getProperty("java.class.path")

    @Test
    fun externalHeadlessMcpProcessServesVaultAndObeysLiveRevocation() = runBlocking {
        val dir = Files.createTempDirectory("pv-mcp-proc").toRealPath()
        val crypto = DesktopCryptoEngine()
        val runtime = HeadlessVaultRuntime(baseDirectory = dir, crypto = crypto)
        val vek = crypto.generateRandom(32).getOrThrow()
        try {
            val db = seedVault(runtime, crypto, vek)
            val issued = runtime.tokenService.issueToken(
                name = "External CLI Agent",
                ttl = McpTokenTtl.NEVER,
                preset = McpPermissionPreset.FULL_CONTROL,
                targets = listOf(VaultTokenTarget(LEGACY_HANDLE, db, vek)),
            )
            val tokenStr = issued.bearerToken.toStringUnsafe()
            issued.close()

            verifyRejectsCliTokenArg(dir)
            verifyLiveProcessSession(dir, tokenStr) {
                runtime.tokenService.revokeToken(db, issued.summary.tokenId, LEGACY_HANDLE)
            }
        } finally {
            vek.fill(0)
            runtime.closeAllBootstraps()
            dir.toFile().deleteRecursively()
        }
    }

    private suspend fun seedVault(
        runtime: HeadlessVaultRuntime,
        crypto: DesktopCryptoEngine,
        vek: ByteArray,
    ): com.passvault.core.database.VaultDatabase {
        val db = runtime.openBootstrap(LEGACY_HANDLE).database()
        val salt = crypto.generateRandom(16).getOrThrow()
        val sentinelKey = crypto.deriveSubkey(vek, "vault:sentinel", 32).getOrThrow()
        val sentinel = crypto.encrypt("PASSVAULT_SENTINEL_V1".encodeToByteArray(), sentinelKey).getOrThrow()
        val now = System.currentTimeMillis()
        db.vaultMetadataDao().insert(
            VaultMetadataEntity(
                vaultId = "vault-proc-e2e",
                formatVersion = 1,
                kdfAlgorithm = "argon2id",
                kdfSalt = salt,
                kdfIterations = 1,
                kdfMemoryKb = 65536,
                kdfParallelism = 1,
                encryptedVek = ByteArray(48),
                vekNonce = ByteArray(24),
                sentinel = CryptoEnvelope.encode(sentinel),
                sentinelNonce = sentinel.nonce,
                createdAt = now,
                lastAccessedAt = now,
                lastPasswordChangeAt = now,
            ),
        )
        sentinelKey.fill(0)
        sentinel.clear()
        return db
    }

    private fun verifyRejectsCliTokenArg(dir: Path) {
        val badProc = ProcessBuilder(javaBin, "-cp", classpath, MCP_MAIN, "--token", "dummy")
            .redirectErrorStream(true)
            .apply { environment()["PASSVAULT_HOME"] = dir.toString() }
            .start()
        assertTrue(badProc.waitFor(20, TimeUnit.SECONDS))
        assertEquals(2, badProc.exitValue())

        val verProc = ProcessBuilder(javaBin, "-cp", classpath, MCP_MAIN, "--version")
            .redirectErrorStream(true)
            .start()
        val verOut = verProc.inputStream.bufferedReader().readText().trim()
        assertTrue(verProc.waitFor(20, TimeUnit.SECONDS))
        assertEquals(0, verProc.exitValue())
        assertTrue(verOut.startsWith("passvault-mcp"))
    }

    private suspend fun verifyLiveProcessSession(
        dir: Path,
        tokenStr: String,
        revokeFromParent: suspend () -> Boolean,
    ) {
        val process = ProcessBuilder(javaBin, "-cp", classpath, MCP_MAIN)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply {
                environment()["PASSVAULT_HOME"] = dir.toString()
                environment()[McpClientConfigGenerator.TOKEN_ENV_NAME] = tokenStr
            }
            .start()
        try {
            val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            fun rpc(line: String): kotlinx.serialization.json.JsonObject {
                writer.write(line)
                writer.newLine()
                writer.flush()
                return Json.parseToJsonElement(requireNotNull(reader.readLine())).jsonObject
            }

            val initReq =
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}"""
            val init = rpc(initReq)
            val serverName = init["result"]!!.jsonObject["serverInfo"]!!
                .jsonObject["name"]!!.jsonPrimitive.content
            assertEquals("PassVault", serverName)

            val itemId = createAndRenderItem(dir, ::rpc)

            // Revoke token from parent while child process stays alive -> immediate -32001 rejection!
            assertTrue(revokeFromParent())
            val revokedReply = rpc(
                """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"vault_info","arguments":{}}}""",
            )
            assertEquals(-32001, revokedReply["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
            assertTrue(itemId.isNotEmpty())
            writer.close()
            assertTrue(process.waitFor(20, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun createAndRenderItem(
        dir: Path,
        rpc: (String) -> kotlinx.serialization.json.JsonObject,
    ): String {
        val created = rpc(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 2)
                put("method", "tools/call")
                put(
                    "params",
                    buildJsonObject {
                        put("name", "item_create")
                        put(
                            "arguments",
                            buildJsonObject {
                                put("type", "API_KEY")
                                put("title", "Headless Prod Key")
                                put(
                                    "data",
                                    buildJsonObject {
                                        put("service", "cloud")
                                        put("key", "sk_live_proc_test")
                                    },
                                )
                            },
                        )
                    },
                )
            }.toString(),
        )
        val itemId = created["result"]!!.jsonObject["structuredContent"]!!
            .jsonObject["id"]!!.jsonPrimitive.content
        val renderedOut = dir.resolve("child-rendered.env")
        val rendered = rpc(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 3)
                put("method", "tools/call")
                put(
                    "params",
                    buildJsonObject {
                        put("name", "secret_render_file")
                        put(
                            "arguments",
                            buildJsonObject {
                                put("template", "TOKEN={{pv://$itemId/key}}")
                                put("outputPath", renderedOut.toString())
                            },
                        )
                    },
                )
            }.toString(),
        )
        assertTrue("result" in rendered)
        assertEquals("TOKEN=sk_live_proc_test", Files.readString(renderedOut))
        return itemId
    }
}
