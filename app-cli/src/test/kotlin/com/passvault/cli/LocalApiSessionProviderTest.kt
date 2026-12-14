package com.passvault.cli

import com.passvault.core.devtools.env.FieldRef
import com.passvault.core.devtools.localapi.BrokerOperation
import com.passvault.core.devtools.localapi.BrokerOperationKind
import com.passvault.core.devtools.localapi.LocalApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.util.Base64
import java.util.ServiceLoader
import java.util.UUID
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LocalApiSessionProviderTest {
    @Test
    fun discoversProviderAndRequiresExplicitActivation() {
        assertIs<LocalApiSessionProvider>(ServiceLoader.load(CliSessionProvider::class.java).single())
        val disabled = LocalApiSessionProvider { name ->
            assertEquals("PASSVAULT_CLI_ENABLED", name)
            "true"
        }
        assertNull(disabled.connect())
        val errors = ByteArrayOutputStream()
        assertEquals(4, PassVaultCli(disabled.connect(), errors = PrintStream(errors)).execute(listOf("list")))
        assertContains(errors.toString(), "enable its Local API")
    }

    @Test
    fun rejectsNonLoopbackConfigurationWithoutEchoingIt() {
        val canary = "secret.invalid"
        val provider = LocalApiSessionProvider {
            when (it) {
                "PASSVAULT_CLI_ENABLED", "PASSVAULT_CLI_PORT" -> "1"
                "PASSVAULT_CLI_HOST" -> canary
                else -> error("Unexpected configuration access")
            }
        }
        val failure = assertFailsWith<BrokerUnavailable> { provider.connect() }
        assertFalse(canary in failure.stackTraceToString() + provider)
        assertNull(failure.cause)
    }

    @Test
    fun readsOnlyApprovedFieldsOverAuthenticatedTlsAndFailsClosedAfterLock() {
        val dir = Files.createTempDirectory("pv-cli")
        val storePath = dir.resolve("tls.p12")
        val cert = dir.resolve("broker.cer")
        val keyFile = Files.createTempFile(dir, "client", ".der")
        val password = UUID.randomUUID().toString()
        val value = "synthetic-private-field"
        try {
            val ext = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) ".exe" else ""
            val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool$ext").toString()
            val process = ProcessBuilder(
                keytool, "-genkeypair", "-alias", "broker", "-keyalg", "EC", "-dname", "CN=broker",
                "-ext", "SAN=IP:127.0.0.1", "-storetype", "PKCS12", "-keystore", storePath.toString(),
                "-storepass", password,
            ).start()
            assertEquals(0, process.waitFor())
            val store = KeyStore.getInstance(storePath.toFile(), password.toCharArray())
            val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            km.init(store, password.toCharArray())
            val tls = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
            Files.write(cert, store.getCertificate("broker").encoded)
            val client = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            Files.write(keyFile, client.private.encoded)
            LocalApi("broker", enabled = true).use { api ->
                val port = api.start("127.0.0.1", tls).port
                api.register("client", client.public, "vault", listOf("item"))
                val settings = mapOf(
                    "ENABLED" to "1", "PORT" to port.toString(), "BROKER" to "broker", "CLIENT" to "client",
                    "VAULT" to "vault", "KEY" to keyFile.toString(), "CERT" to cert.toString(),
                )
                val provider = LocalApiSessionProvider { settings[it.removePrefix("PASSVAULT_CLI_")] }
                verifyFieldsAndEnv(api, provider, value)
                verifyGitAndMcp(api, client, settings)
                if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
                    verifySsh(api, client, settings, dir)
                }
                val active = assertNotNull(provider.connect())
                api.lock()
                assertFailsWith<BrokerUnavailable> { active.list(null, null) }
                val stopped = assertFailsWith<BrokerUnavailable> { provider.connect() }
                assertEquals(BROKER_HELP, stopped.message)
                assertNull(stopped.cause)
            }
        } finally {
            listOf(keyFile, cert, storePath, dir).forEach(Files::deleteIfExists)
        }
    }
    private fun verifyFieldsAndEnv(api: LocalApi, provider: LocalApiSessionProvider, value: String) {
        var approvals = 0
        fun enroll(kind: BrokerOperationKind, binding: JsonObject, response: JsonObject) {
            api.registerOperation(BrokerOperation("client", "vault", kind, binding, {
                approvals++
                it.allowedItems == listOf("item") && it.vault == "vault"
            }, { response }))
        }
        enroll(BrokerOperationKind.FIELD, buildJsonObject { put("item", "item"); put("field", "password") },
            buildJsonObject { put("value", value) })
        enroll(BrokerOperationKind.TOTP, buildJsonObject { put("item", "item") },
            buildJsonObject { put("value", "123456") })
        val items = buildJsonObject { put("items", JsonArray(listOf(JsonPrimitive("item")))) }
        enroll(BrokerOperationKind.SEARCH, buildJsonObject {}, items)
        enroll(BrokerOperationKind.EXPIRATIONS, buildJsonObject {}, items)
        val javaBin = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "java.exe" else "java"
        val executable = Path.of(System.getProperty("java.home"), "bin", javaBin).toRealPath().toString()
        val probe = EnvironmentProbe::class.java
        val classes = Path.of(probe.protectionDomain.codeSource.location.toURI()).toString()
        val command = listOf(executable, "-cp", classes, probe.name)
        val env = buildJsonObject {
            put("command", JsonArray(command.map(::JsonPrimitive)))
            put("references", buildJsonObject { put("TOKEN", "pv://vault/item/password") })
            put("rawOutput", false)
        }
        enroll(BrokerOperationKind.ENV_RESOLVE, env, buildJsonObject { put("TOKEN", value) })
        val session = assertNotNull(provider.connect())
        assertEquals(listOf("item"), session.list(null, null))
        val ref = FieldRef("vault", "item", "password")
        assertEquals(value, session.resolve(ref).concatToString())
        val denied = assertFailsWith<IllegalStateException> { session.resolve(ref.copy(field = "api_token")) }
        assertFalse(value in denied.stackTraceToString() + session + provider)
        assertEquals(listOf("item"), session.search("fixture"))
        assertEquals(listOf("item"), session.expirationCheck())
        assertEquals("123456", session.totp("vault", "item").concatToString())
        val references = mapOf("TOKEN" to ref)
        assertFailsWith<IllegalStateException> { session.resolveInvocation(command + "other", references, false) }
        assertFailsWith<IllegalStateException> { session.resolveInvocation(command, references, true) }
        val capture = ByteArrayOutputStream()
        val cli = PassVaultCli(session, output = PrintStream(capture))
        assertEquals(0, cli.execute(listOf("run", "--env", "TOKEN=pv://vault/item/password", "--") + command))
        val output = capture.toString().lineSequence().filter(String::isNotBlank).toList()
        assertEquals(listOf("[REDACTED]", "[REDACTED]"), output)
        assertEquals(5, approvals)
        (session as AutoCloseable).close()
        assertFailsWith<IllegalStateException> { session.list(null, null) }
    }

    private fun verifyGitAndMcp(
        api: LocalApi,
        keys: KeyPair,
        settings: Map<String, String>,
    ) {
        val client = "developer"
        api.register(client, keys.public, "vault", listOf("item"))
        var saved: String? = null
        for (action in listOf("get", "store", "erase")) {
            val binding = buildJsonObject {
                put("action", action)
                put("host", "example.test")
                put("path", "org/repo")
                put("username", "fixture")
            }
            api.registerOperation(BrokerOperation(client, "vault", BrokerOperationKind.GIT, binding, {
                it.arguments["username"] == JsonPrimitive("fixture")
            }, { request ->
                when (action) {
                    "store" -> {
                        saved = request.arguments.getValue("password").let {
                            (it as JsonPrimitive).content
                        }
                        buildJsonObject {}
                    }
                    "erase" -> {
                        saved = null
                        buildJsonObject {}
                    }
                    else -> saved?.let { value ->
                        buildJsonObject { put("username", "fixture"); put("password", value) }
                    }
                }
            }))
        }
        val binding = buildJsonObject { put("item", "item"); put("tool", "list_redacted_metadata") }
        api.registerOperation(BrokerOperation(
            client, "vault", BrokerOperationKind.MCP_CALL, binding, { true }, { buildJsonObject {} },
        ))
        val config = settings + ("CLIENT" to client)
        val provider = LocalApiSessionProvider { config[it.removePrefix("PASSVAULT_CLI_")] }
        val session = assertNotNull(provider.connect())
        (session as AutoCloseable).use {
            val git = "protocol=https\nhost=example.test\npath=org/repo\n"
            val capture = ByteArrayOutputStream()
            fun credential(action: String, input: String): Int {
                capture.reset()
                return PassVaultCli(session, input.byteInputStream(), PrintStream(capture))
                    .execute(listOf("git-credential", action))
            }
            assertEquals(0, credential("store", git + "username=fixture\npassword=private-fixture\n\n"))
            assertEquals(4, credential("get", git.replace("org/repo", "other") + "\n"))
            assertEquals(0, credential("get", git + "\n"))
            assertEquals("username=fixture\npassword=private-fixture\n\n", capture.toString())
            assertEquals(0, credential("erase", git + "\n"))
            assertNull(saved)
            verifyMcpFrames(session)

        }
    }

    private fun verifyMcpFrames(session: CliSession) {
        val capture = ByteArrayOutputStream()
        val method = """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":"""
        val payload = """{"name":"list_redacted_metadata","arguments":{"vault":"vault","item":"item"}}}"""
        val frames = listOf(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05"}}""",
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
            """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
            method + payload,
        ).joinToString("\n")
        val cli = PassVaultCli(session, frames.byteInputStream(), PrintStream(capture))
        assertEquals(0, cli.execute(listOf("mcp-serve")))
        val replies = capture.toString().lineSequence().filter(String::isNotBlank).toList()
        assertEquals(3, replies.size)
        assertContains(replies.last(), """"text":"item"""")
    }

    private fun verifySsh(api: LocalApi, keys: KeyPair, settings: Map<String, String>, directory: Path) {
        val client = "ssh"
        val algorithm = "ssh-ed25519".toByteArray()
        val signingKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val blob = wire { field(algorithm); field(signingKey.public.encoded.takeLast(32).toByteArray()) }
        val key = Base64.getEncoder().encodeToString(blob)
        val challenge = "synthetic SSH challenge".toByteArray()
        api.register(client, keys.public, "vault", listOf("item"))
        api.registerOperation(BrokerOperation(client, "vault", BrokerOperationKind.SSH_LIST, buildJsonObject {},
            { true }, {
                buildJsonObject {
                    put("keys", JsonArray(listOf(buildJsonObject { put("key", key); put("comment", "fixture") })))
                }
            }))
        val signature = Signature.getInstance("Ed25519").run {
            initSign(signingKey.private)
            update(challenge)
            sign()
        }
        val encoded = Base64.getEncoder().encodeToString(signature)
        val binding = buildJsonObject { put("key", key) }
        api.registerOperation(BrokerOperation(client, "vault", BrokerOperationKind.SSH_SIGN, binding, {
            it.arguments["challenge"] == JsonPrimitive(Base64.getEncoder().encodeToString(challenge))
        }, { buildJsonObject { put("signature", encoded) } }))
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        val path = directory.resolve("agent.sock")
        val config = settings + ("CLIENT" to client)
        val session = assertNotNull(LocalApiSessionProvider { config[it.removePrefix("PASSVAULT_CLI_")] }.connect())
        (session as AutoCloseable).use {
            session.ssh(path).use { agent ->
                val serving = thread(isDaemon = true) { agent.serve() }
                try {
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { socket ->
                        socket.connect(UnixDomainSocketAddress.of(path))
                        val input = DataInputStream(Channels.newInputStream(socket))
                        val output = DataOutputStream(Channels.newOutputStream(socket))
                        fun send(frame: ByteArray): ByteArray {
                            output.field(frame)
                            return input.readNBytes(input.readInt())
                        }
                        assertContentEquals(wire {
                            writeByte(12); writeInt(1); field(blob); field("fixture".toByteArray())
                        }, send(byteArrayOf(11)))
                        val response = wire { writeByte(14); field(wire { field(algorithm); field(signature) }) }
                        val request = wire { writeByte(13); field(blob); field(challenge); writeInt(0) }
                        assertContentEquals(response, send(request))
                        api.revokeClient(client)
                        assertContentEquals(byteArrayOf(5), send(byteArrayOf(11)))
                    }
                } finally {
                    agent.close()
                    serving.join(3000)
                }
            }
        }
    }

    private fun wire(write: DataOutputStream.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use(write)
        return bytes.toByteArray()
    }

    private fun DataOutputStream.field(value: ByteArray) {
        writeInt(value.size)
        write(value)
    }

}
