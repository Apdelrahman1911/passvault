package com.passvault.core.devtools

import com.passvault.core.devtools.git.GitBindings
import com.passvault.core.devtools.git.GitCredential
import com.passvault.core.devtools.git.GitCredentialHelper
import com.passvault.core.devtools.git.GitDestination
import com.passvault.core.devtools.mcp.Grant
import com.passvault.core.devtools.mcp.McpPolicy
import com.passvault.core.devtools.mcp.McpService
import com.passvault.core.devtools.ssh.AgentKey
import com.passvault.core.devtools.ssh.KeyPolicy
import com.passvault.core.devtools.ssh.SshAgent
import com.passvault.core.devtools.ssh.UnixAgentSocket
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.DataInputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.EdECPublicKey
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.NamedParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.HexFormat
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ProtocolVectorTest {
    private val vectors = Json.parseToJsonElement(
        requireNotNull(javaClass.getResource("/devtools/vectors.json")).readText(),
    ).jsonObject
    private val hex = HexFormat.of()

    @Test
    fun socketMatchesEd25519WireFramesAndRevokesOnLock() {
        if (System.getProperty("os.name").startsWith("Windows")) return
        val ssh = vectors.getValue("ssh").jsonObject
        val expected = hex.parseHex(ssh.str("identitiesAnswer"))
        val factory = KeyFactory.getInstance("Ed25519")
        val pub = factory.generatePublic(
            X509EncodedKeySpec(hex.parseHex("302a300506032b6570032100") + expected.copyOfRange(32, 64)),
        ) as EdECPublicKey
        val seed = MessageDigest.getInstance("SHA-256").digest("pv_fixture_ssh-ed".toByteArray())
        val private = factory.generatePrivate(EdECPrivateKeySpec(NamedParameterSpec.ED25519, seed))
        val key = AgentKey(pub, private, "pv_fixture_ssh", KeyPolicy.ALWAYS_CONFIRM)
        val audit = AuditTrail()
        val agent = SshAgent(listOf(key), { _, _ -> true }, audit)
        val dir = Files.createTempDirectory("pv-agent")
        val path = dir.resolve("agent")
        try {
            UnixAgentSocket(path, agent).use { server ->
                val worker = thread(isDaemon = true) { server.serve() }
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
                SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
                    ch.connect(UnixDomainSocketAddress.of(path))
                    fun exchange(name: String): ByteArray {
                        Channels.newOutputStream(ch).write(hex.parseHex(ssh.str(name)))
                        val input = DataInputStream(Channels.newInputStream(ch))
                        return input.readNBytes(input.readInt())
                    }
                    assertContentEquals(expected.drop(4).toByteArray(), exchange("requestIdentities"))
                    val signed = exchange("signRequest")
                    assertContentEquals(hex.parseHex(ssh.str("signResponse")).drop(4).toByteArray(), signed)
                    val verifier = Signature.getInstance("Ed25519")
                    verifier.initVerify(pub)
                    verifier.update("pv_fixture_ssh_challenge".toByteArray())
                    assertTrue(verifier.verify(signed.takeLast(64).toByteArray()))
                    agent.lock()
                    assertContentEquals(byteArrayOf(5), exchange("signRequest"))
                    assertContentEquals(byteArrayOf(12, 0, 0, 0, 0), exchange("requestIdentities"))
                }
                server.close()
                worker.join(2000)
            }
        } finally {
            Files.delete(dir)
        }
        val entries = audit.snapshot()
        assertEquals(listOf(true, true, false, true), entries.map { it.allowed })
        assertTrue(audit.verify(entries))
        assertEquals(false, audit.verify(entries.dropLast(1)))
        assertEquals(false, audit.verify(entries.map { it.copy(allowed = true) }))
    }

    @Test
    fun gitGoldenRequestsAndDenials() {
        val binding = object : GitBindings {
            val entries = mutableMapOf(
                GitDestination("example.test", "fixture.git") to
                    GitCredential("fixture-user@example.test", "pv_fixture_git"),
            )
            override fun get(destination: GitDestination, username: String?) =
                entries[destination]?.takeIf { username == null || username == it.username }
            override fun store(destination: GitDestination, credential: GitCredential) {
                entries[destination] = credential
            }
            override fun erase(destination: GitDestination, username: String?) {
                entries.remove(destination)
            }
        }
        val helper = GitCredentialHelper(binding)
        vectors.getValue("git").jsonArray.map { it.jsonObject }.forEach {
            fun execute() = helper.execute(it.str("operation"), it.str("stdin"))
            if (it.str("decision") == "allow") assertEquals(it.str("stdout"), execute())
            else assertFailsWith<IllegalArgumentException> { execute() }
        }
        for (host in listOf("*.test", "example.test@other", "example.test\u0000", "example.test\r")) {
            assertFailsWith<IllegalArgumentException> { helper.execute("get", "protocol=https\nhost=$host\n\n") }
        }
        assertTrue(binding.entries.isEmpty())
    }

    @Test
    fun privilegedOperationsNeedFreshApprovalAndAnActivePolicy() {
        val grant = Grant("c", "v", "i", "run_with_secret")
        val policy = McpPolicy(true, setOf(grant))
        var approvals = 0
        val audit = AuditTrail()
        val service = McpService(policy, "c", { approvals++; false }, { error("execution denied") }, audit)
        service.dispatch("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
        service.dispatch("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        val params = """{"name":"run_with_secret","arguments":{"vault":"v","item":"i"}}"""
        val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":$params}"""
        assertTrue("error" in requireNotNull(service.dispatch(call)))
        assertEquals(1, approvals)
        val duplicate = call.replace("\"item\":\"i\"", "\"item\":\"other\",\"item\":\"i\"")
        assertTrue("error" in requireNotNull(service.dispatch(duplicate)))
        policy.revoke()
        assertTrue("error" in requireNotNull(service.dispatch(call)))
        assertEquals(1, approvals)
        assertTrue(audit.verify(audit.snapshot()))
    }

    @Test
    fun metadataBudgetPersistsAcrossChannels() {
        val grants = (0..10).map { Grant("c", "v", "item$it", "list_redacted_metadata") }
        val policy = McpPolicy(true, grants.toSet())
        val audit = AuditTrail()
        for ((index, grant) in grants.withIndex()) {
            val channel = McpService(policy, "c", { false }, { true }, audit)
            channel.dispatch("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
            channel.dispatch("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            val args = """{"vault":"v","item":"${grant.item}"}"""
            val params = """{"name":"list_redacted_metadata","arguments":$args}"""
            val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":$params}"""
            assertEquals(index < 10, "result" in requireNotNull(channel.dispatch(call)))
        }
    }

    @Test
    fun scopedMcpGrantsRejectHostileLabelsAndCrossClientCalls() {
        for (entry in vectors.getValue("mcp").jsonArray) {
            val row = entry.jsonObject
            fun grant(name: String): Grant {
                val value = row.getValue(name).jsonObject
                return Grant(value.str("client"), value.str("vault"), value.str("item"), value.str("operation"))
            }
            val requested = grant("request")
            val policy = McpPolicy(true, setOf(grant("grant")))
            val audit = AuditTrail()
            val service = McpService(policy, requested.client, { false }, { true }, audit)
            service.dispatch("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
            service.dispatch("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            val args = """{"vault":"${requested.vault}","item":"${requested.item}"}"""
            val params = """{"name":"${requested.operation}","arguments":$args}"""
            val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":$params}"""
            val allowed = row.str("decision") == "allow"
            assertEquals(allowed, "result" in requireNotNull(service.dispatch(call)))
            assertEquals(allowed, audit.snapshot().last().allowed)
            val injected = call.replace(args, args.dropLast(1) + ""","label":"${row.str("label")}"}""")
            assertTrue("error" in requireNotNull(service.dispatch(injected)))
            assertEquals(false, McpPolicy().permits(requested))
        }
    }
}

private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
