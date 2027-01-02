package com.passvault.cli

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.mcp.McpPermissionPreset
import com.passvault.core.domain.mcp.McpTokenTtl
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.mcp.HeadlessVaultRuntime
import com.passvault.core.mcp.McpClientConfigGenerator
import com.passvault.core.mcp.VaultTokenTarget
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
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
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    private fun mcpCommand(vararg extraArgs: String): List<String> {
        val packaged = System.getProperty("passvault.mcp.bin")?.takeIf { it.isNotBlank() }
        return if (packaged != null) {
            listOf(packaged) + extraArgs
        } else {
            listOf(javaBin, "-cp", classpath, MCP_MAIN) + extraArgs
        }
    }

    @Test
    fun externalHeadlessMcpProcessServesVaultAndObeysLiveRevocation() = runBlocking {
        val dir = Files.createTempDirectory("pv-mcp-proc").toRealPath()
        val crypto = DesktopCryptoEngine()
        val runtime = HeadlessVaultRuntime(baseDirectory = dir, crypto = crypto)
        var vek: ByteArray? = null
        try {
            val (db, unlockedVek) = seedVault(runtime, crypto)
            vek = unlockedVek
            val issued = runtime.tokenService.issueToken(
                name = "External CLI Agent",
                ttl = McpTokenTtl.NEVER,
                preset = McpPermissionPreset.FULL_CONTROL,
                targets = listOf(VaultTokenTarget(LEGACY_HANDLE, db, unlockedVek)),
            )
            val tokenStr = issued.bearerToken.toStringUnsafe()
            issued.close()

            verifyRejectsCliTokenArg(dir)
            val renderDir = Files.createTempDirectory("pv-mcp-proc-out").toRealPath()
            try {
                verifyLiveProcessSession(dir, renderDir, tokenStr) {
                    runtime.tokenService.revokeToken(db, issued.summary.tokenId, LEGACY_HANDLE)
                }
            } finally {
                renderDir.toFile().deleteRecursively()
            }
        } finally {
            vek?.fill(0)
            runtime.closeAllBootstraps()
            dir.toFile().deleteRecursively()
        }
    }

    private suspend fun seedVault(
        runtime: HeadlessVaultRuntime,
        crypto: DesktopCryptoEngine,
    ): Pair<com.passvault.core.database.VaultDatabase, ByteArray> {
        val db = runtime.openBootstrap(LEGACY_HANDLE, allowCreate = true).database()
        val repo = VaultRepositoryImpl(db.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
        val password = SensitiveText.from("Headless-Proc-Pass!2026")
        val vek = try {
            repo.create(password).getOrThrow()
            repo.unlock(password).getOrThrow()
            repo.withUnlockedSession { it.copyOf() }
        } finally {
            password.clear()
        }
        return db to vek
    }

    private fun verifyRejectsCliTokenArg(dir: Path) {
        val badProc = ProcessBuilder(mcpCommand("--token", "dummy"))
            .redirectErrorStream(true)
            .apply { environment()["PASSVAULT_HOME"] = dir.toString() }
            .start()
        assertTrue(badProc.waitFor(20, TimeUnit.SECONDS))
        assertEquals(2, badProc.exitValue())

        val verProc = ProcessBuilder(mcpCommand("--version"))
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val verOut = verProc.inputStream.bufferedReader().readText().trim()
        assertTrue(verProc.waitFor(20, TimeUnit.SECONDS))
        assertEquals(0, verProc.exitValue())
        assertTrue(verOut.startsWith("passvault-mcp"), "Unexpected --version stdout: $verOut")
    }

    private suspend fun verifyLiveProcessSession(
        dir: Path,
        renderDir: Path,
        tokenStr: String,
        revokeFromParent: suspend () -> Boolean,
    ) {
        val process = ProcessBuilder(mcpCommand())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply {
                environment()["PASSVAULT_HOME"] = dir.toString()
                environment()[McpClientConfigGenerator.TOKEN_ENV_NAME] = tokenStr
            }
            .start()
        try {
            val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            fun rpcRaw(line: String): Pair<kotlinx.serialization.json.JsonObject, String> {
                writer.write(line)
                writer.newLine()
                writer.flush()
                val rawReply = requireNotNull(reader.readLine())
                return Json.parseToJsonElement(rawReply).jsonObject to rawReply
            }
            fun rpc(line: String): kotlinx.serialization.json.JsonObject = rpcRaw(line).first

            val initReq =
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}"""
            val init = rpc(initReq)
            val serverName = init["result"]!!.jsonObject["serverInfo"]!!
                .jsonObject["name"]!!.jsonPrimitive.content
            assertEquals("PassVault", serverName)

            val itemId = createAndRenderItem(renderDir, ::rpc)
            verifyBinaryAttachmentRoundtrip(renderDir, itemId, ::rpcRaw)

            // Revoke token from parent while child process stays alive -> immediate -32001 rejection!
            assertTrue(revokeFromParent())
            val revokedReply = rpc(
                """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"vault_info","arguments":{}}}""",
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

    private fun verifyBinaryAttachmentRoundtrip(
        dir: Path,
        itemId: String,
        rpcRaw: (String) -> Pair<kotlinx.serialization.json.JsonObject, String>,
    ) {
        val binaryBytes = ByteArray(1536) { idx -> ((idx * 17 + 0x5A) and 0xFF).toByte() }
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(binaryBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val encodedB64 = Base64.getEncoder().encodeToString(binaryBytes)
        val attachmentId = uploadAndListAttachment(dir, itemId, binaryBytes, expectedSha, encodedB64, rpcRaw)
        downloadAndDeleteAttachment(dir, itemId, attachmentId, binaryBytes, expectedSha, encodedB64, rpcRaw)
    }

    @Suppress("LongParameterList")
    private fun uploadAndListAttachment(
        dir: Path,
        itemId: String,
        binaryBytes: ByteArray,
        expectedSha: String,
        encodedB64: String,
        rpcRaw: (String) -> Pair<kotlinx.serialization.json.JsonObject, String>,
    ): String {
        val sourceFile = dir.resolve("device-cert.p12")
        Files.write(sourceFile, binaryBytes)
        val (uploadResp, uploadLine) = rpcRaw(
            toolCallJson(
                id = 5,
                name = "attachment_upload",
                args = buildJsonObject {
                    put("itemId", itemId)
                    put("sourcePath", sourceFile.toString())
                    put("mimeType", "application/x-pkcs12")
                },
            ),
        )
        assertFalse(encodedB64 in uploadLine)
        val uploaded = uploadResp["result"]!!.jsonObject["structuredContent"]!!.jsonObject
        val attachmentId = uploaded["attachmentId"]!!.jsonPrimitive.content
        assertEquals(expectedSha, uploaded["sha256"]!!.jsonPrimitive.content)

        val (listResp, listLine) = rpcRaw(
            toolCallJson(id = 6, name = "attachment_list", args = buildJsonObject { put("itemId", itemId) }),
        )
        assertFalse(encodedB64 in listLine)
        val listItems = listResp["result"]!!.jsonObject["structuredContent"]!!
            .jsonObject["attachments"]!!.jsonArray
        assertEquals(1, listItems.size)
        assertEquals(attachmentId, listItems[0].jsonObject["attachmentId"]!!.jsonPrimitive.content)
        return attachmentId
    }

    @Suppress("LongParameterList")
    private fun downloadAndDeleteAttachment(
        dir: Path,
        itemId: String,
        attachmentId: String,
        binaryBytes: ByteArray,
        expectedSha: String,
        encodedB64: String,
        rpcRaw: (String) -> Pair<kotlinx.serialization.json.JsonObject, String>,
    ) {
        val downloadFile = dir.resolve("device-cert-out.p12")
        val (dlResp, dlLine) = rpcRaw(
            toolCallJson(
                id = 7,
                name = "attachment_download",
                args = buildJsonObject {
                    put("itemId", itemId)
                    put("attachmentId", attachmentId)
                    put("outputPath", downloadFile.toString())
                },
            ),
        )
        assertFalse(encodedB64 in dlLine)
        val dl = dlResp["result"]!!.jsonObject["structuredContent"]!!.jsonObject
        assertEquals(binaryBytes.size.toLong(), dl["bytesWritten"]!!.jsonPrimitive.long)
        assertEquals(expectedSha, dl["sha256"]!!.jsonPrimitive.content)
        assertContentEquals(binaryBytes, Files.readAllBytes(downloadFile))
        if (Files.getFileStore(downloadFile).supportsFileAttributeView("posix")) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(downloadFile),
            )
        }
        val (delResp, _) = rpcRaw(
            toolCallJson(
                id = 8,
                name = "attachment_delete",
                args = buildJsonObject {
                    put("itemId", itemId)
                    put("attachmentId", attachmentId)
                    put("confirm", true)
                },
            ),
        )
        assertTrue(delResp["result"]!!.jsonObject["structuredContent"]!!.jsonObject["deleted"]!!.jsonPrimitive.boolean)
    }

    private fun toolCallJson(id: Int, name: String, args: kotlinx.serialization.json.JsonObject): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "tools/call")
            put("params", buildJsonObject { put("name", name); put("arguments", args) })
        }.toString()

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
