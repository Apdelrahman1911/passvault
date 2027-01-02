package com.passvault.core.mcp

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.database.repository.FolderRepositoryImpl
import com.passvault.core.domain.model.Folder
import com.passvault.core.domain.model.FolderId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HeadlessMcpCliAdminTest {
    private val json = Json { ignoreUnknownKeys = false }
    private val strongPassword = "C0rrect-H0rse-B@ttery-St4ple!9"

    private data class CliResult(val exitCode: Int, val stdout: String, val stderr: String)

    private fun runVault(
        dir: Path,
        args: List<String>,
        stdin: String = "",
        jsonMode: Boolean = false,
        ttyReader: ((String) -> CharArray?)? = null,
    ): CliResult {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val io = HeadlessCliIo(
            env = mapOf("PASSVAULT_HOME" to dir.toString()),
            input = ByteArrayInputStream(stdin.toByteArray(Charsets.UTF_8)),
            output = PrintStream(out, true, Charsets.UTF_8),
            errors = PrintStream(err, true, Charsets.UTF_8),
            ttyPasswordReader = ttyReader,
        )
        val rc = HeadlessMcpCliAdmin.runVault(args, jsonMode, io)
        return CliResult(rc, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun runToken(
        dir: Path,
        args: List<String>,
        stdin: String = "",
        jsonMode: Boolean = false,
        ttyReader: ((String) -> CharArray?)? = null,
    ): CliResult {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val io = HeadlessCliIo(
            env = mapOf("PASSVAULT_HOME" to dir.toString()),
            input = ByteArrayInputStream(stdin.toByteArray(Charsets.UTF_8)),
            output = PrintStream(out, true, Charsets.UTF_8),
            errors = PrintStream(err, true, Charsets.UTF_8),
            ttyPasswordReader = ttyReader,
        )
        val rc = HeadlessMcpCliAdmin.runMcpToken(args, jsonMode, io)
        return CliResult(rc, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    @Test
    fun vaultInitSupportsStdinAndTtyAndRejectsDuplicatesAndPasswordFlags() {
        val dir = Files.createTempDirectory("pv-cli-init").toRealPath()
        val ttyDir = Files.createTempDirectory("pv-cli-tty").toRealPath()
        try {
            assertEquals(2, runVault(dir, listOf("init", "--password", strongPassword)).exitCode)
            assertEquals(2, runVault(dir, listOf("init", "-p", strongPassword)).exitCode)
            assertEquals(2, runVault(dir, listOf("init", "--password=$strongPassword")).exitCode)
            assertEquals(2, runVault(dir, listOf("init")).exitCode)

            val weak = runVault(dir, listOf("init", "--password-stdin"), stdin = "short\n", jsonMode = true)
            assertEquals(1, weak.exitCode)

            val created = runVault(
                dir, listOf("init", "--password-stdin"), stdin = "$strongPassword\n", jsonMode = true,
            )
            assertEquals(0, created.exitCode, created.stderr + created.stdout)
            val data = json.parseToJsonElement(created.stdout.trim()).jsonObject["data"]!!.jsonObject
            assertTrue(data["created"]!!.jsonPrimitive.boolean)

            val dup = runVault(dir, listOf("init", "--password-stdin"), stdin = "$strongPassword\n", jsonMode = true)
            assertEquals(1, dup.exitCode)

            var mismatchCalls = 0
            val mismatch = runVault(ttyDir, listOf("init")) { _ ->
                if (mismatchCalls++ == 0) strongPassword.toCharArray() else "Different-Pass!999".toCharArray()
            }
            assertEquals(2, mismatch.exitCode)

            val ttyOk = runVault(ttyDir, listOf("init")) { _ -> strongPassword.toCharArray() }
            assertEquals(0, ttyOk.exitCode, ttyOk.stderr)
        } finally {
            dir.toFile().deleteRecursively()
            ttyDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun tokenCreateListRevokeCoversAllPresetsTtlsEnvFileAndGuards() {
        val dir = Files.createTempDirectory("pv-cli-tok").toRealPath()
        val outDir = Files.createTempDirectory("pv-cli-env").toRealPath()
        try {
            assertEquals(0, runVault(dir, listOf("init", "--password-stdin"), stdin = "$strongPassword\n").exitCode)
            verifySecretFlagAndAuthGuards(dir)
            verifyEnvFileCreationAndGuards(dir, outDir)
            verifyAllTtlsPresetsAndRevocation(dir)
        } finally {
            dir.toFile().deleteRecursively()
            outDir.toFile().deleteRecursively()
        }
    }

    private fun verifySecretFlagAndAuthGuards(dir: Path) {
        assertEquals(2, runToken(dir, listOf("create", "--name", "Bad", "--password", strongPassword)).exitCode)
        assertEquals(2, runToken(dir, listOf("create", "--name", "Bad", "--token", "pvm1_abc")).exitCode)
        val wrongPw = runToken(
            dir,
            listOf("create", "--name", "Bad", "--password-stdin"),
            stdin = "Wrong-Master-Pass!99\n",
            jsonMode = true,
        )
        assertEquals(1, wrongPw.exitCode)
    }

    private fun verifyEnvFileCreationAndGuards(dir: Path, outDir: Path) {
        val envFile = outDir.resolve("mcp.env")
        val res = runToken(
            dir,
            listOf(
                "create", "--name", "SSH Mac", "--ttl", "never", "--preset", "blind-use",
                "--output-env-file", envFile.toString(), "--password-stdin",
            ),
            stdin = "$strongPassword\n",
            jsonMode = true,
        )
        assertEquals(0, res.exitCode, res.stdout + res.stderr)
        assertFalse("pvm1_" in res.stdout, "Raw token must not print to stdout when --output-env-file is used")
        val envText = Files.readString(envFile).trim()
        assertTrue(envText.startsWith("PASSVAULT_MCP_TOKEN=pvm1_"))
        if (Files.getFileStore(envFile).supportsFileAttributeView("posix")) {
            val perms = Files.getPosixFilePermissions(envFile)
            assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms)
        }
        val noOverwrite = runToken(
            dir,
            listOf("create", "--name", "Dup", "--output-env-file", envFile.toString(), "--password-stdin"),
            stdin = "$strongPassword\n",
        )
        assertEquals(1, noOverwrite.exitCode)
        val withOverwrite = runToken(
            dir,
            listOf(
                "create", "--name", "Dup", "--output-env-file", envFile.toString(),
                "--overwrite", "--password-stdin",
            ),
            stdin = "$strongPassword\n",
        )
        assertEquals(0, withOverwrite.exitCode, withOverwrite.stderr)
        val insideVault = runToken(
            dir,
            listOf(
                "create", "--name", "BadPath",
                "--output-env-file", dir.resolve("leak.env").toString(),
                "--password-stdin",
            ),
            stdin = "$strongPassword\n",
        )
        assertEquals(1, insideVault.exitCode)
    }

    private fun verifyAllTtlsPresetsAndRevocation(dir: Path) {
        val cases = listOf(
            "15m" to "blind-use",
            "1h" to "read-use",
            "24h" to "read-write",
            "7d" to "full-control",
            "30d" to "blind-use",
            "never" to "full-control",
        )
        val createdIds = cases.mapIndexed { idx, (ttl, preset) ->
            val res = runToken(
                dir,
                listOf("create", "--name", "T$idx", "--ttl", ttl, "--preset", preset, "--password-stdin"),
                stdin = "$strongPassword\n",
                jsonMode = true,
            )
            assertEquals(0, res.exitCode, res.stdout + res.stderr)
            val data = json.parseToJsonElement(res.stdout.trim()).jsonObject["data"]!!.jsonObject
            assertTrue(data["token"]!!.jsonPrimitive.content.startsWith("pvm1_"))
            data["tokenId"]!!.jsonPrimitive.content
        }
        val listed = runToken(dir, listOf("list", "--password-stdin"), stdin = "$strongPassword\n", jsonMode = true)
        assertEquals(0, listed.exitCode, listed.stderr)
        assertFalse("pvm1_" in listed.stdout)
        val arr = json.parseToJsonElement(listed.stdout.trim()).jsonObject["data"]!!.jsonArray
        assertTrue(arr.size >= createdIds.size)

        val revOne = runToken(
            dir,
            listOf("revoke", "--id", createdIds.first(), "--password-stdin"),
            stdin = "$strongPassword\n",
            jsonMode = true,
        )
        assertEquals(0, revOne.exitCode, revOne.stdout + revOne.stderr)
        val revMissing = runToken(
            dir,
            listOf("revoke", "--id", createdIds.first(), "--password-stdin"),
            stdin = "$strongPassword\n",
        )
        assertEquals(1, revMissing.exitCode)
        val revAll = runToken(dir, listOf("revoke", "--all", "--password-stdin"), stdin = "$strongPassword\n")
        assertEquals(0, revAll.exitCode, revAll.stderr)
        val emptyList = runToken(dir, listOf("list", "--password-stdin"), stdin = "$strongPassword\n", jsonMode = true)
        assertEquals(0, json.parseToJsonElement(emptyList.stdout.trim()).jsonObject["data"]!!.jsonArray.size)
    }

    @Test
    fun tokenCreateValidatesOptionalFolderScope() = runBlocking {
        val dir = Files.createTempDirectory("pv-cli-folder").toRealPath()
        try {
            assertEquals(0, runVault(dir, listOf("init", "--password-stdin"), stdin = "$strongPassword\n").exitCode)
            val missing = runToken(
                dir,
                listOf("create", "--name", "Scoped", "--folder", "no-such-folder", "--password-stdin"),
                stdin = "$strongPassword\n",
            )
            assertEquals(1, missing.exitCode)
            val folderId = FolderId("folder-cli-1")
            seedFolder(dir, folderId)
            val ok = runToken(
                dir,
                listOf("create", "--name", "Scoped", "--folder", folderId.value, "--password-stdin"),
                stdin = "$strongPassword\n",
                jsonMode = true,
            )
            assertEquals(0, ok.exitCode, ok.stdout + ok.stderr)
            val data = json.parseToJsonElement(ok.stdout.trim()).jsonObject["data"]!!.jsonObject
            assertEquals(folderId.value, data["folderId"]!!.jsonPrimitive.content)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private suspend fun seedFolder(dir: Path, folderId: FolderId) {
        val crypto = DesktopCryptoEngine()
        val runtime = HeadlessVaultRuntime(baseDirectory = dir, crypto = crypto)
        try {
            val db = runtime.openBootstrap("legacy", allowCreate = false).database()
            val repo = com.passvault.core.database.repository.VaultRepositoryImpl(
                db.vaultMetadataDao(),
                crypto,
                com.passvault.core.crypto.VaultKeyHierarchy(crypto),
            )
            val pw = com.passvault.core.domain.model.SensitiveText.from(strongPassword)
            val vek = try {
                repo.unlock(pw).getOrThrow()
                repo.withUnlockedSession { it.copyOf() }
            } finally {
                pw.clear()
            }
            try {
                FolderRepositoryImpl(db.folderDao(), crypto, EphemeralVaultSession(vek))
                    .save(
                        Folder(
                            id = folderId,
                            parentId = null,
                            name = "Ops",
                            icon = null,
                            sortOrder = 0,
                            createdAt = kotlin.time.Instant.fromEpochMilliseconds(1_750_000_000_000L),
                        ),
                    )
                    .getOrThrow()
            } finally {
                vek.fill(0)
            }
        } finally {
            runtime.closeAllBootstraps()
            runtime.close()
        }
    }
}
