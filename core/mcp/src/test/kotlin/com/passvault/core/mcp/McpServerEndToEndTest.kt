package com.passvault.core.mcp

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.mcp.McpPermissionPreset
import com.passvault.core.domain.mcp.McpTokenTtl
import com.passvault.core.domain.model.SensitiveText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/** Helper main invoked by [McpServerEndToEndTest] to verify cross-platform env injection & masking. */
object EchoSecretEnvHelper {
    @JvmStatic
    fun main(args: Array<String>) {
        val secret = System.getenv("TEST_API_KEY").orEmpty()
        println("RAW=$secret")
        println("B64=${java.util.Base64.getEncoder().encodeToString(secret.toByteArray())}")
    }
}

class McpServerEndToEndTest {
    private val crypto = DesktopCryptoEngine()

    private class MutableClock(var currentMillis: Long) : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(currentMillis)
    }

    private suspend fun setupVaultFixture(
        clock: MutableClock,
        handle: String = LEGACY_VAULT_HANDLE,
    ): Triple<Path, HeadlessVaultRuntime, ByteArray> {
        val dir = Files.createTempDirectory("pv-mcp-e2e").toRealPath()
        val runtime = HeadlessVaultRuntime(baseDirectory = dir, crypto = crypto, clock = clock)
        val bootstrap = runtime.openBootstrap(handle, allowCreate = true)
        val db = bootstrap.database()
        val repo = VaultRepositoryImpl(db.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
        val password = SensitiveText.from("Mcp!E2e#V4ult%Key9876")
        val vek = try {
            repo.create(password).getOrThrow()
            repo.unlock(password).getOrThrow()
            repo.withUnlockedSession { it.copyOf() }
        } finally {
            password.clear()
        }
        return Triple(dir, runtime, vek)
    }

    private suspend fun callOk(server: McpJsonRpcServer, id: Int, tool: String, args: JsonObject): JsonObject {
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "tools/call")
            put("params", buildJsonObject { put("name", tool); put("arguments", args) })
        }
        val resp = requireNotNull(server.handleLine(req.toString()))
        assertTrue("result" in resp, "Expected ok result for $tool, got: $resp")
        return resp["result"]!!.jsonObject["structuredContent"]!!.jsonObject
    }

    private suspend fun callErr(server: McpJsonRpcServer, id: Int, tool: String, args: JsonObject): Int {
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "tools/call")
            put("params", buildJsonObject { put("name", tool); put("arguments", args) })
        }
        val resp = requireNotNull(server.handleLine(req.toString()))
        return resp["error"]!!.jsonObject["code"]!!.jsonPrimitive.int
    }

    @Test
    fun `mcp server covers protocol handshake resources and all 18 item types`() = runTest {
        val clock = MutableClock(1_750_000_000_000L)
        val (dir, runtime, vek) = setupVaultFixture(clock)
        try {
            val db = runtime.openBootstrap(LEGACY_VAULT_HANDLE).database()
            val issued = runtime.tokenService.issueToken(
                name = "Full Agent",
                ttl = McpTokenTtl.ONE_HOUR,
                preset = McpPermissionPreset.FULL_CONTROL,
                targets = listOf(VaultTokenTarget(LEGACY_VAULT_HANDLE, db, vek)),
            )
            val tokenChars = issued.bearerToken.expose()
            try {
                val server = McpJsonRpcServer(runtime, { tokenChars })
                verifyHandshakeAndToolsList(server)
                verifyAll18ItemTypes(server)
                verifyResourcesAndAudit(server, dir, runtime)
            } finally {
                tokenChars.fill('\u0000')
                issued.close()
            }
        } finally {
            vek.fill(0)
            runtime.closeAllBootstraps()
            dir.toFile().deleteRecursively()
        }
    }

    private suspend fun verifyHandshakeAndToolsList(server: McpJsonRpcServer) {
        val initReq = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}"""
        val init = requireNotNull(server.handleLine(initReq))
        assertEquals("2025-11-25", init["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals(null, server.handleLine("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
        val toolsResp = requireNotNull(server.handleLine("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""))
        val tools = toolsResp["result"]!!.jsonObject["tools"]!!.jsonArray
        assertEquals(32, tools.size)
        val resResp = requireNotNull(server.handleLine("""{"jsonrpc":"2.0","id":3,"method":"resources/list"}"""))
        assertEquals(3, resResp["result"]!!.jsonObject["resources"]!!.jsonArray.size)
    }

    private suspend fun verifyAll18ItemTypes(server: McpJsonRpcServer) {
        var reqId = 10
        for (type in VaultItemType.entries) {
            val data = samplePayloadFor(type)
            val created = callOk(
                server,
                reqId++,
                "item_create",
                buildJsonObject {
                    put("type", type.name)
                    put("title", "Sample ${type.name}")
                    put("data", data)
                },
            )
            val itemId = created["id"]!!.jsonPrimitive.content
            val fetched = callOk(server, reqId++, "item_get", buildJsonObject { put("itemId", itemId) })
            assertEquals(type.name, fetched["type"]!!.jsonPrimitive.content)
            assertEquals("Sample ${type.name}", fetched["title"]!!.jsonPrimitive.content)
            if (type == VaultItemType.LOGIN) {
                val totp = callOk(server, reqId++, "totp_generate", buildJsonObject { put("itemId", itemId) })
                assertEquals(6, totp["code"]!!.jsonPrimitive.content.length)
            }
        }
        val listed = callOk(server, reqId, "item_list", buildJsonObject { put("limit", 50) })
        assertEquals(18, listed["items"]!!.jsonArray.size)
    }

    private suspend fun verifyResourcesAndAudit(server: McpJsonRpcServer, dir: Path, runtime: HeadlessVaultRuntime) {
        val statusReq =
            """{"jsonrpc":"2.0","id":90,"method":"resources/read","params":{"uri":"passvault://vault/status"}}"""
        val statusRes = requireNotNull(server.handleLine(statusReq))
        assertTrue("FULL_CONTROL" in statusRes.toString())
        val summaryReq =
            """{"jsonrpc":"2.0","id":91,"method":"resources/read","params":{"uri":"passvault://vault/summary"}}"""
        val summaryRes = requireNotNull(server.handleLine(summaryReq))
        val summaryText = summaryRes["result"]!!.jsonObject["contents"]!!.jsonArray[0]
            .jsonObject["text"]!!.jsonPrimitive.content
        assertTrue("\"activeItems\":18" in summaryText, "Unexpected summary: $summaryText")
        assertTrue(runtime.auditStore.verifyChain())
        val auditText = Files.readString(dir.resolve("mcp/mcp-audit.jsonl"))
        assertFalse("pvm1_" in auditText)
        assertFalse("SuperSecretPass!" in auditText)
    }

    @Test
    fun `secret usage helpers inject redact and enforce SSRF guards`() = runBlocking {
        val clock = MutableClock(1_750_000_000_000L)
        val (dir, runtime, vek) = setupVaultFixture(clock)
        try {
            val db = runtime.openBootstrap(LEGACY_VAULT_HANDLE).database()
            val issued = runtime.tokenService.issueToken(
                name = "Blind Runner",
                ttl = McpTokenTtl.NEVER,
                preset = McpPermissionPreset.FULL_CONTROL,
                targets = listOf(VaultTokenTarget(LEGACY_VAULT_HANDLE, db, vek)),
            )
            val tokenChars = issued.bearerToken.expose()
            try {
                val server = McpJsonRpcServer(runtime, { tokenChars })
                val secretVal = "pv_synthetic_secret_987654321"
                val created = callOk(
                    server,
                    1,
                    "item_create",
                    buildJsonObject {
                        put("type", "API_KEY")
                        put("title", "Deploy Token")
                        put("data", buildJsonObject { put("service", "ci"); put("key", secretVal) })
                    },
                )
                val itemId = created["id"]!!.jsonPrimitive.content
                verifyRenderFileAndRunCommand(server, dir, itemId, secretVal)
                verifySsrfBlocking(server, itemId)
            } finally {
                tokenChars.fill('\u0000')
                issued.close()
            }
        } finally {
            vek.fill(0)
            runtime.closeAllBootstraps()
            dir.toFile().deleteRecursively()
        }
    }

    private suspend fun verifyRenderFileAndRunCommand(
        server: McpJsonRpcServer,
        dir: Path,
        itemId: String,
        secretVal: String,
    ) {
        val outDir = Files.createTempDirectory("pv-mcp-render-out").toRealPath()
        val outFile = outDir.resolve("rendered.env")
        try {
            val rendered = callOk(
                server, 2, "secret_render_file",
                buildJsonObject {
                    put("template", "API_KEY={{pv://$itemId/key}}\n")
                    put("outputPath", outFile.toString())
                },
            )
            assertEquals(1, rendered["placeholdersResolved"]!!.jsonPrimitive.int)
            assertEquals("API_KEY=$secretVal\n", Files.readString(outFile))
        } finally {
            outDir.toFile().deleteRecursively()
        }
        val badRender = buildJsonObject {
            put("template", "BAD={{pv://$itemId/key}}")
            put("outputPath", dir.resolve("x.env").toString())
        }
        assertEquals(-32602, callErr(server, 29, "secret_render_file", badRender))

        val exeExt = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) ".exe" else ""
        val javaBin = Path.of(System.getProperty("java.home"), "bin", "java$exeExt").toString()
        val cp = System.getProperty("java.class.path")
        val runRes = callOk(
            server,
            3,
            "secret_run_command",
            buildJsonObject {
                put(
                    "command",
                    buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive(javaBin))
                        add(kotlinx.serialization.json.JsonPrimitive("-cp"))
                        add(kotlinx.serialization.json.JsonPrimitive(cp))
                        add(kotlinx.serialization.json.JsonPrimitive(EchoSecretEnvHelper::class.java.name))
                    },
                )
                put("env", buildJsonObject { put("TEST_API_KEY", "pv://$itemId/key") })
            },
        )
        assertEquals(0, runRes["exitCode"]!!.jsonPrimitive.int)
        val out = runRes["output"]!!.jsonPrimitive.content
        assertFalse(secretVal in out)
        assertTrue("[REDACTED]" in out)
    }

    private suspend fun verifySsrfBlocking(server: McpJsonRpcServer, itemId: String) {
        val blockedUrls = listOf(
            "http://example.com/api",
            "https://localhost/secret",
            "https://127.0.0.1/secret",
            "https://169.254.169.254/latest/meta-data/",
            "https://10.0.0.5/internal",
            "https://100.64.0.1/cgnat",
            "https://[::1]/loopback",
            "https://[fc00::1]/ula",
        )
        blockedUrls.forEachIndexed { idx, badUrl ->
            val errCode = callErr(
                server,
                100 + idx,
                "secret_http_request",
                buildJsonObject {
                    put("method", "GET")
                    put("url", badUrl)
                    put("headers", buildJsonObject { put("Authorization", "Bearer {{pv://$itemId/key}}") })
                },
            )
            assertEquals(-32602, errCode, "Expected SSRF rejection for $badUrl")
        }
        assertFailsWith<IllegalArgumentException> {
            McpSecretUsageHelpers.validateHttpsUriAndAddresses("https://evil.test/x") {
                arrayOf(InetAddress.getByName("169.254.169.254"))
            }
        }
        assertTrue(McpSecretUsageHelpers.isRestrictedAddress(InetAddress.getByName("192.168.1.10")))
    }

    @Test
    fun `scope presets folders tags generators health trash TTL never-expires and revocation work`() = runTest {
        val clock = MutableClock(1_750_000_000_000L)
        val (dir, runtime, vek) = setupVaultFixture(clock)
        try {
            val db = runtime.openBootstrap(LEGACY_VAULT_HANDLE).database()
            val fullToken = runtime.tokenService.issueToken(
                "Admin",
                McpTokenTtl.NEVER,
                McpPermissionPreset.FULL_CONTROL,
                listOf(VaultTokenTarget(LEGACY_VAULT_HANDLE, db, vek)),
            )
            val blindToken = runtime.tokenService.issueToken(
                "Blind",
                McpTokenTtl.FIFTEEN_MINUTES,
                McpPermissionPreset.BLIND_USE_ONLY,
                listOf(VaultTokenTarget(LEGACY_VAULT_HANDLE, db, vek)),
            )
            val fullChars = fullToken.bearerToken.expose()
            val blindChars = blindToken.bearerToken.expose()
            try {
                val adminServer = McpJsonRpcServer(runtime, { fullChars })
                val blindServer = McpJsonRpcServer(runtime, { blindChars })
                verifyOrgGeneratorHealthAndTrash(adminServer)
                assertEquals(-32003, callErr(blindServer, 40, "item_create", buildJsonObject {
                    put("type", "SECURE_NOTE"); put("title", "Blocked")
                }))
                // Advance 10 years: 15m token expires, Never expires token still works.
                clock.currentMillis += 10L * 365 * 24 * 60 * 60 * 1000L
                assertEquals(-32001, callErr(blindServer, 41, "vault_info", JsonObject(emptyMap())))
                assertNotNull(callOk(adminServer, 42, "vault_info", JsonObject(emptyMap()))["activeVault"])
                // Revoke admin token live -> immediate -32001 on next call.
                assertTrue(runtime.tokenService.revokeToken(db, fullToken.summary.tokenId, LEGACY_VAULT_HANDLE))
                assertEquals(-32001, callErr(adminServer, 43, "vault_info", JsonObject(emptyMap())))
            } finally {
                fullChars.fill('\u0000')
                blindChars.fill('\u0000')
                fullToken.close()
                blindToken.close()
            }
        } finally {
            vek.fill(0)
            runtime.closeAllBootstraps()
            dir.toFile().deleteRecursively()
        }
    }

    private suspend fun verifyOrgGeneratorHealthAndTrash(server: McpJsonRpcServer) {
        val folder = callOk(server, 1, "folder_save", buildJsonObject { put("name", "Work") })
        val folderId = folder["id"]!!.jsonPrimitive.content
        assertEquals(1, callOk(server, 2, "folder_list", JsonObject(emptyMap()))["folders"]!!.jsonArray.size)
        val tag = callOk(server, 3, "tag_save", buildJsonObject { put("name", "prod"); put("color", "#ff0000") })
        val tagId = tag["id"]!!.jsonPrimitive.content
        assertEquals(1, callOk(server, 4, "tag_list", JsonObject(emptyMap()))["tags"]!!.jsonArray.size)

        val genPwd = callOk(
            server,
            5,
            "generate_secret",
            buildJsonObject { put("mode", "password"); put("length", 20) },
        )
        assertEquals(20, genPwd["value"]!!.jsonPrimitive.content.length)
        val genPhrase = callOk(
            server,
            6,
            "generate_secret",
            buildJsonObject { put("mode", "passphrase"); put("wordCount", 8) },
        )
        assertEquals(8, genPhrase["value"]!!.jsonPrimitive.content.split("-").size)
        val genUser = callOk(
            server,
            7,
            "generate_secret",
            buildJsonObject {
                put("mode", "username")
                put("usernameMode", "plus_address")
                put("user", "dev")
                put("site", "github")
                put("domain", "example.com")
            },
        )
        assertTrue(genUser["value"]!!.jsonPrimitive.content.startsWith("dev+github."))

        val created = callOk(
            server,
            8,
            "item_create",
            buildJsonObject {
                put("type", "LOGIN")
                put("title", "Weak Login")
                put("folderId", folderId)
                put("tags", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(tagId)) })
                put("data", buildJsonObject { put("username", "u"); put("password", "weak1") })
            },
        )
        val itemId = created["id"]!!.jsonPrimitive.content
        verifyUnknownFolderAndTagRejected(server, itemId)
        val health = callOk(server, 9, "health_audit", JsonObject(emptyMap()))
        assertEquals(1, health["weakCount"]!!.jsonPrimitive.int)
        callOk(server, 10, "item_trash", buildJsonObject { put("itemId", itemId) })
        assertEquals(1, callOk(server, 11, "trash_list", JsonObject(emptyMap()))["items"]!!.jsonArray.size)
        val emptied = callOk(server, 12, "trash_empty", JsonObject(emptyMap()))
        assertEquals(1, emptied["removedCount"]!!.jsonPrimitive.int)
        callOk(server, 13, "folder_delete", buildJsonObject { put("folderId", folderId) })
        callOk(server, 14, "tag_delete", buildJsonObject { put("tagId", tagId) })
    }

    private suspend fun verifyUnknownFolderAndTagRejected(server: McpJsonRpcServer, itemId: String) {
        assertEquals(
            -32602,
            callErr(
                server,
                81,
                "item_create",
                buildJsonObject {
                    put("type", "SECURE_NOTE")
                    put("title", "Bad Tag")
                    put("tags", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("nonexistent-tag")) })
                },
            ),
        )
        assertEquals(
            -32602,
            callErr(
                server,
                82,
                "item_create",
                buildJsonObject {
                    put("type", "SECURE_NOTE")
                    put("title", "Bad Folder")
                    put("folderId", "nonexistent-folder")
                },
            ),
        )
        assertEquals(
            -32602,
            callErr(
                server,
                83,
                "item_update",
                buildJsonObject {
                    put("itemId", itemId)
                    put("tags", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("nonexistent-tag")) })
                },
            ),
        )
    }

    @Test
    fun `server version prefers passvault app version then jpackage app version`() {
        assertEquals("1.0.11", PassVaultMcpMain.resolveServerVersion { key ->
            mapOf("passvault.app.version" to "1.0.11", "jpackage.app-version" to "1.0.9")[key]
        })
        assertEquals("1.0.11", PassVaultMcpMain.resolveServerVersion { key ->
            mapOf("jpackage.app-version" to "1.0.11")[key]
        })
        assertEquals("1.0.0", PassVaultMcpMain.resolveServerVersion { null })
    }

    @Suppress("CyclomaticComplexMethod")
    private fun samplePayloadFor(type: VaultItemType): JsonObject = when (type) {
        VaultItemType.LOGIN -> buildJsonObject {
            put("username", "alice")
            put("password", "SuperSecretPass!2026")
            put("totpUri", "otpauth://totp/PassVault:alice?secret=JBSWY3DPEHPK3PXP&issuer=PassVault")
        }
        VaultItemType.CREDIT_CARD, VaultItemType.DEBIT_CARD -> buildJsonObject {
            put("holder", "Alice"); put("number", "4111111111111111"); put("month", 12); put("year", 2030)
        }
        VaultItemType.SECURE_NOTE -> buildJsonObject { put("text", "Confidential memo") }
        VaultItemType.IDENTITY -> buildJsonObject { put("fullName", "Alice Example"); put("email", "a@example.com") }
        VaultItemType.PASSPORT -> buildJsonObject { put("holder", "Alice"); put("number", "P1234567") }
        VaultItemType.DRIVERS_LICENSE -> buildJsonObject { put("holder", "Alice"); put("number", "DL9876") }
        VaultItemType.SSH_KEY -> buildJsonObject { put("publicKey", "ssh-ed25519 AAAA"); put("privateKey", "PRIVATE") }
        VaultItemType.API_KEY -> buildJsonObject { put("service", "stripe"); put("key", "sk_test_synthetic") }
        VaultItemType.WIFI_CREDENTIAL -> buildJsonObject { put("ssid", "LabNet"); put("password", "WifiSecret99!") }
        VaultItemType.DATABASE_CREDENTIAL -> buildJsonObject {
            put("engine", "postgres"); put("host", "db.internal"); put("port", 5432); put("password", "DbPass!2026")
        }
        VaultItemType.SERVER_CREDENTIAL -> buildJsonObject {
            put("host", "srv.internal"); put("port", 22); put("user", "ops"); put("password", "SrvPass!2026")
        }
        VaultItemType.LICENSE_KEY -> buildJsonObject { put("product", "IDE"); put("license", "LIC-1234-5678") }
        VaultItemType.RECOVERY_CODES -> buildJsonObject {
            put("service", "github")
            put("codes", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("RC-0001")) })
        }
        VaultItemType.BANK_ACCOUNT -> buildJsonObject { put("bank", "Test Bank"); put("account", "000123456") }
        VaultItemType.ENCRYPTED_FILE -> buildJsonObject { put("files", Json.parseToJsonElement("[]")) }
        VaultItemType.CERTIFICATE -> buildJsonObject { put("issuer", "Internal CA"); put("chainPem", "PEM") }
        VaultItemType.CUSTOM_TEMPLATE -> buildJsonObject { put("templateId", "tpl-1"); put("templateRevision", "r1") }
    }
}
