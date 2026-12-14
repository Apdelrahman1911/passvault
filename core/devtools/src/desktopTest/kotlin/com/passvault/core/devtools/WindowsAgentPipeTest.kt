package com.passvault.core.devtools

import com.passvault.core.devtools.ssh.AgentKey
import com.passvault.core.devtools.ssh.DefaultWindowsAgentPipeProvider
import com.passvault.core.devtools.ssh.KeyPolicy
import com.passvault.core.devtools.ssh.SshAgent
import com.passvault.core.devtools.ssh.buildLogonSidSddl
import com.passvault.core.devtools.ssh.openWindowsAgentPipe
import com.passvault.core.devtools.ssh.requireValidWindowsPipeName
import com.passvault.core.devtools.ssh.serveAgentFrames
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.RandomAccessFile
import java.security.KeyPairGenerator
import java.security.interfaces.EdECPublicKey
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WindowsAgentPipeTest {
    @Test
    fun pipeNameAndSddlValidationEnforceStrictLocalBoundaries() {
        assertEquals(
            """\\.\pipe\passvault-ssh-agent""",
            requireValidWindowsPipeName("""\\.\pipe\passvault-ssh-agent"""),
        )
        assertEquals(
            """\\.\pipe\openssh-ssh-agent""",
            requireValidWindowsPipeName("""\\.\pipe\openssh-ssh-agent"""),
        )
        assertFailsWith<IllegalArgumentException> { requireValidWindowsPipeName("""\\remote\pipe\ssh""") }
        assertFailsWith<IllegalArgumentException> { requireValidWindowsPipeName("""\\.\pipe\..\escape""") }
        assertFailsWith<IllegalArgumentException> { requireValidWindowsPipeName("""\\.\pipe\a/b""") }
        assertEquals(
            "O:S-1-5-21-100-200-300-1001D:P(A;;GA;;;S-1-5-21-100-200-300-1001)",
            buildLogonSidSddl("S-1-5-21-100-200-300-1001"),
        )
        assertFailsWith<IllegalArgumentException> { buildLogonSidSddl("WD") }
    }

    @Test
    fun serveAgentFramesHandlesIdentitiesAndRejectsOversizedFrames() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val key = AgentKey(pair.public as EdECPublicKey, pair.private, "win-pipe-key", KeyPolicy.ALWAYS_CONFIRM)
        val agent = SshAgent(listOf(key), { _, _ -> false }, AuditTrail())

        val reqBytes = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out ->
                out.writeInt(1)
                out.writeByte(11) // SSH_AGENTC_REQUEST_IDENTITIES
            }
        }.toByteArray()
        val respBytes = ByteArrayOutputStream()
        serveAgentFrames(
            inputStream = ByteArrayInputStream(reqBytes),
            outputStream = respBytes,
            handle = agent.connection(),
            closePeer = {},
        )

        val reply = DataInputStream(ByteArrayInputStream(respBytes.toByteArray()))
        val frameLen = reply.readInt()
        assertTrue(frameLen > 5)
        assertEquals(12, reply.readUnsignedByte()) // SSH_AGENT_IDENTITIES_ANSWER
        assertEquals(1, reply.readInt())

        // Oversized frame terminates connection cleanly without writing output.
        val oversized = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { it.writeInt(1024 * 1024) }
        }.toByteArray()
        val emptyResp = ByteArrayOutputStream()
        serveAgentFrames(ByteArrayInputStream(oversized), emptyResp, agent.connection(), {})
        assertEquals(0, emptyResp.size())
    }

    @Test
    fun liveWindowsNamedPipeRoundTripsOpenSshIdentities() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val key = AgentKey(pair.public as EdECPublicKey, pair.private, "win-live-key", KeyPolicy.ALWAYS_CONFIRM)
        val agent = SshAgent(listOf(key), { _, _ -> false }, AuditTrail())
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
            assertFailsWith<IllegalArgumentException> {
                openWindowsAgentPipe(agent, DefaultWindowsAgentPipeProvider)
            }
            return
        }

        val pipeName = """\\.\pipe\passvault-ssh-agent-test-${UUID.randomUUID()}"""
        val executor = Executors.newSingleThreadExecutor()
        DefaultWindowsAgentPipeProvider.openPrivatePipe(pipeName, agent::connection).use { server ->
            val future = executor.submit { server.serve() }
            try {
                verifyWindowsPipeIdentityQuery(pipeName)
            } finally {
                server.close()
                future.get(5, TimeUnit.SECONDS)
                executor.shutdownNow()
            }
        }
    }

    private fun verifyWindowsPipeIdentityQuery(pipeName: String) {
        val request = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out ->
                out.writeInt(1)
                out.writeByte(11)
            }
        }.toByteArray()
        RandomAccessFile(pipeName, "rw").use { client ->
            client.write(request)
            val lenBuf = ByteArray(4)
            client.readFully(lenBuf)
            val respLen = DataInputStream(ByteArrayInputStream(lenBuf)).readInt()
            assertTrue(respLen > 5)
            val payload = ByteArray(respLen)
            client.readFully(payload)
            val payloadIn = DataInputStream(ByteArrayInputStream(payload))
            assertEquals(12, payloadIn.readUnsignedByte())
            assertEquals(1, payloadIn.readInt())
        }
    }
}
