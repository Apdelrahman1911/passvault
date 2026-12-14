package com.passvault.cli

import com.passvault.core.devtools.localapi.BrokerOperation
import com.passvault.core.devtools.localapi.BrokerOperationKind
import com.passvault.core.devtools.localapi.LocalApi
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

private const val CLI_MAIN = "com.passvault.cli.PassVaultCliMain"
private const val FIXTURE_VALUE = "synthetic-qualification-value"

class CompanionProcessTest {
    private val exeExt = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) ".exe" else ""
    private val java = Path.of(System.getProperty("java.home"), "bin", "java$exeExt").toString()
    private val classpath: String get() = requireNotNull(System.getProperty("passvault.test.classpath"))

    @Test
    fun productionCliUsesEnrolledLocalApiForGitSshAndMcp() {
        if (System.getProperty("passvault.test.classpath") == null) return
        val dir = Files.createTempDirectory("pv-companion").toRealPath()
        try {
            val cert = dir.resolve("broker.cer")
            val clientKey = Files.createTempFile(dir, "client", ".der",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            Files.write(clientKey, pair.private.encoded)
            val tls = tls(dir, cert)
            LocalApi("broker", enabled = true).use { api ->
                val port = api.start("127.0.0.1", tls).port
                api.register("client", pair.public, "vault", listOf("item"))
                enroll(api, dir)
                val settings = mapOf(
                    "ENABLED" to "1", "HOST" to "127.0.0.1", "PORT" to port.toString(), "BROKER" to "broker",
                    "CLIENT" to "client", "VAULT" to "vault", "KEY" to clientKey.toString(), "CERT" to cert.toString(),
                ).mapKeys { (key, _) -> "PASSVAULT_CLI_$key" }
                fun cli(vararg args: String) = ProcessBuilder(java, "-cp", classpath, CLI_MAIN, *args).apply {
                    environment().putAll(settings)
                }

                val (code, output) = run(cli("list", "--json"))
                assertEquals(0, code)
                assertEquals("[\"item\"]", Json.parseToJsonElement(output).jsonObject.getValue("data").toString())
                verifyGit(dir, settings)
                verifyMcp(cli("mcp-serve"))
                val socket = dir.resolve("agent.sock")
                verifySsh(cli("ssh-agent", "--socket", socket.toString()), socket)
                api.lock()
                val (lockedCode, lockedOutput) = run(cli("list", "--json"))
                assertEquals(4, lockedCode)
                assertTrue("\"locked\"" in lockedOutput && "\"item\"" !in lockedOutput)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun tls(dir: Path, cert: Path): SSLContext {
        val storeFile = dir.resolve("tls.p12")
        val password = UUID.randomUUID().toString()
        val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool$exeExt").toString()
        assertEquals(0, run(ProcessBuilder(keytool,
            "-genkeypair", "-alias", "broker", "-keyalg", "EC", "-dname", "CN=broker",
            "-ext", "SAN=IP:127.0.0.1", "-storetype", "PKCS12", "-keystore", storeFile.toString(),
            "-storepass", password)).first)
        val store = KeyStore.getInstance(storeFile.toFile(), password.toCharArray())
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        managers.init(store, password.toCharArray())
        Files.write(cert, store.getCertificate("broker").encoded)
        return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
    }

    private fun enroll(api: LocalApi, dir: Path) {
        val gitBinding = buildJsonObject {
            put("action", "get")
            put("host", "git.example.invalid")
            put("path", "repo")
            put("username", "qualification-user")
        }
        api.registerOperation(BrokerOperation("client", "vault", BrokerOperationKind.GIT, gitBinding, { true }) {
            buildJsonObject {
                put("username", "qualification-user")
                put("password", FIXTURE_VALUE)
            }
        })

        val sshKey = dir.resolve("ssh-test")
        val keygen = ProcessBuilder("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", sshKey.toString())
        assertEquals(0, run(keygen).first)
        val blob = Files.readString(dir.resolve("ssh-test.pub")).split(' ')[1]
        api.registerOperation(BrokerOperation("client", "vault", BrokerOperationKind.SSH_LIST, JsonObject(emptyMap()),
            { true }) {
            Json.parseToJsonElement("""{"keys":[{"key":"$blob","comment":"qualification-key"}]}""").jsonObject
        })

        val mcpBinding = buildJsonObject {
            put("item", "item")
            put("tool", "list_redacted_metadata")
        }
        api.registerOperation(BrokerOperation("client", "vault", BrokerOperationKind.MCP_CALL, mcpBinding, { true }) {
            JsonObject(emptyMap())
        })
    }

    private fun verifyGit(dir: Path, settings: Map<String, String>) {
        val helper = "!f() { \"\$PV_TEST_JAVA\" -cp \"\$PV_TEST_CLASSPATH\" $CLI_MAIN git-credential \"\$@\"; }; f"
        val process = ProcessBuilder("git", "-c", "credential.helper=$helper", "-c", "credential.useHttpPath=true",
            "credential", "fill").directory(dir.toFile()).apply {
            environment().putAll(settings)
            environment()["PV_TEST_JAVA"] = java
            environment()["PV_TEST_CLASSPATH"] = classpath
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_TERMINAL_PROMPT"] = "0"
        }
        val (code, output) = run(
            process, "protocol=https\nhost=git.example.invalid\npath=repo\nusername=qualification-user\n\n",
        )
        assertEquals(0, code)
        assertTrue("password=$FIXTURE_VALUE" in output, "Git did not obtain the enrolled fixture")
        assertTrue("username=qualification-user" in output)
    }

    private fun verifyMcp(process: ProcessBuilder) {
        val request = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
            {"jsonrpc":"2.0","method":"notifications/initialized"}
            {"jsonrpc":"2.0","id":2,"method":"tools/list"}
            {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"list_redacted_metadata","arguments":{"vault":"vault","item":"item"}}}
            {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"read_secret","arguments":{"vault":"vault","item":"item"}}}
        """.trimIndent() + "\n"
        val (code, output) = run(process, request)
        assertEquals(0, code)
        val replies = output.trim().lines().map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(4, replies.size)
        assertTrue("PassVault" in replies[0].getValue("result").toString())
        assertTrue("list_redacted_metadata" in replies[1].getValue("result").toString())
        assertTrue("\"item\"" in replies[2].getValue("result").toString())
        assertTrue("Denied" in replies[3].getValue("error").toString())
        assertTrue(FIXTURE_VALUE !in output)
    }

    private fun verifySsh(process: ProcessBuilder, socket: Path) {
        val server = process.redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!Files.exists(socket) && server.isAlive && System.nanoTime() < deadline) Thread.sleep(50)
            assertTrue(Files.exists(socket))
            val (code, identities) = run(ProcessBuilder("ssh-add", "-l").apply {
                environment()["SSH_AUTH_SOCK"] = socket.toString()
            })
            assertEquals(0, code)
            assertTrue("qualification-key" in identities)
        } finally {
            server.destroyForcibly()
            server.waitFor(5, TimeUnit.SECONDS)
        }
    }

    private fun run(builder: ProcessBuilder, request: String = ""): Pair<Int, String> {
        val process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            process.outputStream.use { it.write(request.toByteArray()) }
            assertTrue(process.waitFor(25, TimeUnit.SECONDS), "Companion command timed out")
            return process.exitValue() to process.inputStream.bufferedReader().use { it.readText() }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
