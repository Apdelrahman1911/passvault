package com.passvault.core.mcp

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.mcp.McpPermissionPreset
import com.passvault.core.domain.mcp.McpTokenTtl
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.AttachmentPolicy
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class McpAttachmentHandlersTest {
    private class FixedClock(private val epochMillis: Long) : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(epochMillis)
    }

    private suspend fun setupVaultFixture(): Triple<Path, HeadlessVaultRuntime, ByteArray> {
        val dir = Files.createTempDirectory("pv-mcp-att-test").toRealPath()
        val crypto = DesktopCryptoEngine()
        val runtime = HeadlessVaultRuntime(baseDirectory = dir, crypto = crypto, clock = FixedClock(1_750_000_000_000L))
        val db = runtime.openBootstrap(LEGACY_VAULT_HANDLE, allowCreate = true).database()
        val repo = VaultRepositoryImpl(db.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
        val password = SensitiveText.from("Mcp!Att#V4ult%Key9876")
        val vek = try {
            repo.create(password).getOrThrow()
            repo.unlock(password).getOrThrow()
            repo.withUnlockedSession { it.copyOf() }
        } finally {
            password.clear()
        }
        return Triple(dir, runtime, vek)
    }

    private suspend fun callRaw(server: McpJsonRpcServer, id: Int, tool: String, args: JsonObject): JsonObject {
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "tools/call")
            put("params", buildJsonObject { put("name", tool); put("arguments", args) })
        }
        return requireNotNull(server.handleLine(req.toString()))
    }

    private suspend fun callOk(
        server: McpJsonRpcServer,
        id: Int,
        tool: String,
        args: JsonObject,
    ): Pair<JsonObject, String> {
        val resp = callRaw(server, id, tool, args)
        assertTrue("result" in resp, "Expected ok result for $tool, got: $resp")
        return resp["result"]!!.jsonObject["structuredContent"]!!.jsonObject to resp.toString()
    }

    private suspend fun callErr(server: McpJsonRpcServer, id: Int, tool: String, args: JsonObject): Int {
        val resp = callRaw(server, id, tool, args)
        assertTrue("error" in resp, "Expected error for $tool, got: $resp")
        return resp["error"]!!.jsonObject["code"]!!.jsonPrimitive.int
    }

    @Test
    fun `path-only binary attachments roundtrip blind-safe download and scope checks`() = runBlocking {
        val (dir, runtime, vek) = setupVaultFixture()
        val workDir = Files.createTempDirectory("pv-mcp-att-work").toRealPath()
        try {
            val db = runtime.openBootstrap(LEGACY_VAULT_HANDLE).database()
            val fullIssued = runtime.tokenService.issueToken(
                name = "Full Agent",
                ttl = McpTokenTtl.ONE_HOUR,
                preset = McpPermissionPreset.FULL_CONTROL,
                targets = listOf(VaultTokenTarget(LEGACY_VAULT_HANDLE, db, vek)),
            )
            val blindIssued = runtime.tokenService.issueToken(
                name = "Blind Agent",
                ttl = McpTokenTtl.ONE_HOUR,
                preset = McpPermissionPreset.BLIND_USE_ONLY,
                targets = listOf(VaultTokenTarget(LEGACY_VAULT_HANDLE, db, vek)),
            )
            val fullChars = fullIssued.bearerToken.expose()
            val blindChars = blindIssued.bearerToken.expose()
            try {
                val fullServer = McpJsonRpcServer(runtime, { fullChars })
                val blindServer = McpJsonRpcServer(runtime, { blindChars })
                verifyRoundtripAndBlindDownload(fullServer, blindServer, workDir)
                verifyFolderScopeEnforcement(runtime, db, vek, fullServer, workDir)
            } finally {
                fullChars.fill('\u0000')
                blindChars.fill('\u0000')
                fullIssued.close()
                blindIssued.close()
            }
        } finally {
            vek.fill(0)
            runtime.closeAllBootstraps()
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }

    private suspend fun verifyRoundtripAndBlindDownload(
        fullServer: McpJsonRpcServer,
        blindServer: McpJsonRpcServer,
        workDir: Path,
    ) {
        val (created, _) = callOk(
            fullServer,
            1,
            "item_create",
            buildJsonObject {
                put("type", "CERTIFICATE")
                put("title", "Signing Cert")
                put("data", buildJsonObject { put("issuer", "Internal CA") })
            },
        )
        val itemId = created["id"]!!.jsonPrimitive.content
        val payload = ByteArray(2048) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val expectedSha = sha256Hex(payload)
        val payloadB64 = Base64.getEncoder().encodeToString(payload)
        val attachmentId = verifyUploadAndList(fullServer, blindServer, workDir, itemId, payload, expectedSha, payloadB64)
        verifyBlindDownloadAndOverwrite(blindServer, workDir, itemId, attachmentId, payload, expectedSha, payloadB64)
        verifyDeleteConfirmation(fullServer, blindServer, itemId, attachmentId)
    }

    @Suppress("LongParameterList")
    private suspend fun verifyUploadAndList(
        fullServer: McpJsonRpcServer,
        blindServer: McpJsonRpcServer,
        workDir: Path,
        itemId: String,
        payload: ByteArray,
        expectedSha: String,
        payloadB64: String,
    ): String {
        val srcFile = workDir.resolve("signing.p12")
        Files.write(srcFile, payload)
        assertEquals(
            -32003,
            callErr(
                blindServer,
                2,
                "attachment_upload",
                buildJsonObject { put("itemId", itemId); put("sourcePath", srcFile.toString()) },
            ),
        )
        val (uploaded, uploadWire) = callOk(
            fullServer,
            3,
            "attachment_upload",
            buildJsonObject {
                put("itemId", itemId)
                put("sourcePath", srcFile.toString())
                put("fileName", "signing-bundle.p12")
                put("mimeType", "application/x-pkcs12")
            },
        )
        val attachmentId = uploaded["attachmentId"]!!.jsonPrimitive.content
        assertEquals("signing-bundle.p12", uploaded["fileName"]!!.jsonPrimitive.content)
        assertEquals(payload.size.toLong(), uploaded["sizeBytes"]!!.jsonPrimitive.long)
        assertEquals(expectedSha, uploaded["sha256"]!!.jsonPrimitive.content)
        assertFalse(payloadB64 in uploadWire)

        val (listed, listWire) = callOk(blindServer, 4, "attachment_list", buildJsonObject { put("itemId", itemId) })
        val entries = listed["attachments"]!!.jsonArray
        assertEquals(1, entries.size)
        assertEquals(attachmentId, entries[0].jsonObject["attachmentId"]!!.jsonPrimitive.content)
        assertFalse(payloadB64 in listWire)
        return attachmentId
    }

    @Suppress("LongParameterList")
    private suspend fun verifyBlindDownloadAndOverwrite(
        blindServer: McpJsonRpcServer,
        workDir: Path,
        itemId: String,
        attachmentId: String,
        payload: ByteArray,
        expectedSha: String,
        payloadB64: String,
    ) {
        val outFile = workDir.resolve("materialized.p12")
        val dlArgs = buildJsonObject {
            put("itemId", itemId)
            put("attachmentId", attachmentId)
            put("outputPath", outFile.toString())
        }
        val (downloaded, downloadWire) = callOk(blindServer, 5, "attachment_download", dlArgs)
        assertEquals(payload.size.toLong(), downloaded["bytesWritten"]!!.jsonPrimitive.long)
        assertEquals(expectedSha, downloaded["sha256"]!!.jsonPrimitive.content)
        assertFalse(payloadB64 in downloadWire)
        assertContentEquals(payload, Files.readAllBytes(outFile))
        if (Files.getFileStore(outFile).supportsFileAttributeView("posix")) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(outFile),
            )
        }
        assertEquals(-32602, callErr(blindServer, 6, "attachment_download", dlArgs))
        val (overwritten, _) = callOk(
            blindServer,
            7,
            "attachment_download",
            buildJsonObject {
                put("itemId", itemId)
                put("attachmentId", attachmentId)
                put("outputPath", outFile.toString())
                put("overwrite", true)
            },
        )
        assertEquals(expectedSha, overwritten["sha256"]!!.jsonPrimitive.content)
    }

    private suspend fun verifyDeleteConfirmation(
        fullServer: McpJsonRpcServer,
        blindServer: McpJsonRpcServer,
        itemId: String,
        attachmentId: String,
    ) {
        val confirmArgs = buildJsonObject {
            put("itemId", itemId)
            put("attachmentId", attachmentId)
            put("confirm", true)
        }
        assertEquals(-32003, callErr(blindServer, 8, "attachment_delete", confirmArgs))
        assertEquals(
            -32602,
            callErr(
                fullServer,
                9,
                "attachment_delete",
                buildJsonObject { put("itemId", itemId); put("attachmentId", attachmentId); put("confirm", false) },
            ),
        )
        val (deleted, _) = callOk(fullServer, 10, "attachment_delete", confirmArgs)
        assertTrue(deleted["deleted"]!!.jsonPrimitive.boolean)
        val (afterDelete, _) = callOk(fullServer, 11, "attachment_list", buildJsonObject { put("itemId", itemId) })
        assertEquals(0, afterDelete["attachments"]!!.jsonArray.size)
    }

    private suspend fun verifyFolderScopeEnforcement(
        runtime: HeadlessVaultRuntime,
        db: com.passvault.core.database.VaultDatabase,
        vek: ByteArray,
        fullServer: McpJsonRpcServer,
        workDir: Path,
    ) {
        val (folderA, _) = callOk(fullServer, 20, "folder_save", buildJsonObject { put("name", "Folder A") })
        val (folderB, _) = callOk(fullServer, 21, "folder_save", buildJsonObject { put("name", "Folder B") })
        val folderAId = folderA["id"]!!.jsonPrimitive.content
        val folderBId = folderB["id"]!!.jsonPrimitive.content
        val (itemB, _) = callOk(
            fullServer,
            22,
            "item_create",
            buildJsonObject {
                put("type", "SECURE_NOTE")
                put("title", "Note B")
                put("folderId", folderBId)
                put("data", buildJsonObject { put("text", "b") })
            },
        )
        val itemBId = itemB["id"]!!.jsonPrimitive.content
        val scopedIssued = runtime.tokenService.issueToken(
            name = "Folder A Only",
            ttl = McpTokenTtl.ONE_HOUR,
            preset = McpPermissionPreset.FULL_CONTROL,
            targets = listOf(VaultTokenTarget(LEGACY_VAULT_HANDLE, db, vek)),
            folderId = folderAId,
        )
        val scopedChars = scopedIssued.bearerToken.expose()
        try {
            val scopedServer = McpJsonRpcServer(runtime, { scopedChars })
            assertEquals(
                -32003,
                callErr(scopedServer, 23, "attachment_list", buildJsonObject { put("itemId", itemBId) }),
            )
            val src = workDir.resolve("scoped.bin").also { Files.write(it, byteArrayOf(1, 2, 3)) }
            assertEquals(
                -32003,
                callErr(
                    scopedServer,
                    24,
                    "attachment_upload",
                    buildJsonObject { put("itemId", itemBId); put("sourcePath", src.toString()) },
                ),
            )
        } finally {
            scopedChars.fill('\u0000')
            scopedIssued.close()
        }
    }

    @Test
    fun `attachment tools enforce base64 ban symlink directory vault-dir size and count limits`() = runBlocking {
        val (dir, runtime, vek) = setupVaultFixture()
        val workDir = Files.createTempDirectory("pv-mcp-att-guards").toRealPath()
        try {
            val db = runtime.openBootstrap(LEGACY_VAULT_HANDLE).database()
            val issued = runtime.tokenService.issueToken(
                name = "Guard Tester",
                ttl = McpTokenTtl.ONE_HOUR,
                preset = McpPermissionPreset.FULL_CONTROL,
                targets = listOf(VaultTokenTarget(LEGACY_VAULT_HANDLE, db, vek)),
            )
            val chars = issued.bearerToken.expose()
            try {
                val server = McpJsonRpcServer(runtime, { chars })
                val (created, _) = callOk(
                    server,
                    1,
                    "item_create",
                    buildJsonObject {
                        put("type", "ENCRYPTED_FILE")
                        put("title", "Binary Locker")
                        put("data", buildJsonObject {})
                    },
                )
                val itemId = created["id"]!!.jsonPrimitive.content
                verifyPathAndBase64Guards(server, dir, workDir, itemId)
                verifySizeAndCountLimits(server, workDir, itemId)
            } finally {
                chars.fill('\u0000')
                issued.close()
            }
        } finally {
            vek.fill(0)
            runtime.closeAllBootstraps()
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }

    private suspend fun verifyPathAndBase64Guards(
        server: McpJsonRpcServer,
        vaultDir: Path,
        workDir: Path,
        itemId: String,
    ) {
        val realFile = workDir.resolve("real.bin").also { Files.write(it, byteArrayOf(9, 8, 7, 6)) }
        val attachmentId = verifyUploadSourceGuards(server, vaultDir, workDir, itemId, realFile)
        verifyDownloadAndSymlinkGuards(server, vaultDir, workDir, itemId, attachmentId, realFile)
    }

    private suspend fun verifyUploadSourceGuards(
        server: McpJsonRpcServer,
        vaultDir: Path,
        workDir: Path,
        itemId: String,
        realFile: Path,
    ): String {
        assertEquals(
            -32602,
            callErr(
                server,
                2,
                "attachment_upload",
                buildJsonObject {
                    put("itemId", itemId)
                    put("sourcePath", realFile.toString())
                    put("base64Content", "CQgHBg==")
                },
            ),
        )
        assertEquals(
            -32602,
            callErr(
                server,
                3,
                "attachment_upload",
                buildJsonObject { put("itemId", itemId); put("sourcePath", workDir.toString()) },
            ),
        )
        assertEquals(
            -32602,
            callErr(
                server,
                4,
                "attachment_upload",
                buildJsonObject { put("itemId", itemId); put("sourcePath", vaultDir.resolve("vault.db").toString()) },
            ),
        )
        val (uploaded, _) = callOk(
            server,
            5,
            "attachment_upload",
            buildJsonObject { put("itemId", itemId); put("sourcePath", realFile.toString()) },
        )
        return uploaded["attachmentId"]!!.jsonPrimitive.content
    }

    @Suppress("LongParameterList")
    private suspend fun verifyDownloadAndSymlinkGuards(
        server: McpJsonRpcServer,
        vaultDir: Path,
        workDir: Path,
        itemId: String,
        attachmentId: String,
        realFile: Path,
    ) {
        assertEquals(
            -32602,
            callErr(
                server,
                6,
                "attachment_download",
                buildJsonObject {
                    put("itemId", itemId)
                    put("attachmentId", attachmentId)
                    put("outputPath", workDir.resolve("bad.bin").toString())
                    put("returnBase64", true)
                },
            ),
        )
        assertEquals(
            -32602,
            callErr(
                server,
                7,
                "attachment_download",
                buildJsonObject {
                    put("itemId", itemId)
                    put("attachmentId", attachmentId)
                    put("outputPath", vaultDir.resolve("escape.bin").toString())
                },
            ),
        )
        val symlinkSource = workDir.resolve("link-src.bin")
        if (runCatching { Files.createSymbolicLink(symlinkSource, realFile) }.isSuccess) {
            assertEquals(
                -32602,
                callErr(
                    server,
                    8,
                    "attachment_upload",
                    buildJsonObject { put("itemId", itemId); put("sourcePath", symlinkSource.toString()) },
                ),
            )
            assertEquals(
                -32602,
                callErr(
                    server,
                    9,
                    "attachment_download",
                    buildJsonObject {
                        put("itemId", itemId)
                        put("attachmentId", attachmentId)
                        put("outputPath", symlinkSource.toString())
                        put("overwrite", true)
                    },
                ),
            )
        }
        callOk(
            server,
            10,
            "attachment_delete",
            buildJsonObject { put("itemId", itemId); put("attachmentId", attachmentId); put("confirm", true) },
        )
    }

    private suspend fun verifySizeAndCountLimits(server: McpJsonRpcServer, workDir: Path, itemId: String) {
        // Sparse oversized file (> MAX_FILE_SIZE_BYTES) rejected before streaming.
        val hugeFile = workDir.resolve("oversized.bin")
        FileChannel.open(
            hugeFile,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            StandardOpenOption.SPARSE,
        ).use { ch ->
            ch.position(AttachmentPolicy.MAX_FILE_SIZE_BYTES)
            ch.write(ByteBuffer.wrap(byteArrayOf(1)))
        }
        assertEquals(
            -32602,
            callErr(
                server,
                30,
                "attachment_upload",
                buildJsonObject { put("itemId", itemId); put("sourcePath", hugeFile.toString()) },
            ),
        )
        Files.deleteIfExists(hugeFile)

        // Per-item count limit (MAX_ATTACHMENTS_PER_CREDENTIAL = 20; 21st rejected).
        val tiny = workDir.resolve("tiny.bin").also { Files.write(it, byteArrayOf(42)) }
        for (i in 1..AttachmentPolicy.MAX_ATTACHMENTS_PER_CREDENTIAL) {
            callOk(
                server,
                100 + i,
                "attachment_upload",
                buildJsonObject {
                    put("itemId", itemId)
                    put("sourcePath", tiny.toString())
                    put("fileName", "slot-$i.bin")
                },
            )
        }
        assertEquals(
            -32602,
            callErr(
                server,
                200,
                "attachment_upload",
                buildJsonObject {
                    put("itemId", itemId)
                    put("sourcePath", tiny.toString())
                    put("fileName", "overflow.bin")
                },
            ),
        )
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
