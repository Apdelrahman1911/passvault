package com.passvault.cli

import com.passvault.core.devtools.AuditTrail
import com.passvault.core.devtools.env.FieldRef
import com.passvault.core.devtools.git.GitBindings
import com.passvault.core.devtools.git.GitCredential
import com.passvault.core.devtools.git.GitCredentialHelper
import com.passvault.core.devtools.git.GitDestination
import com.passvault.core.devtools.mcp.McpPolicy
import com.passvault.core.devtools.mcp.McpService
import com.passvault.core.devtools.ssh.AgentTransport
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class CliSshPipeTest {
    @Test
    fun sshAgentPipeOptionRoutesToSessionPipeTransport() {
        var capturedPipe: String? = null
        var served = false
        var closed = false
        val session = object : CliSession {
            override fun list(vault: String?, type: String?) = emptyList<String>()
            override fun canRead(ref: FieldRef) = false
            override fun resolve(ref: FieldRef) = CharArray(0)
            override fun approve(command: List<String>, references: Map<String, FieldRef>) = false
            override fun expirationCheck() = emptyList<String>()
            override fun ssh(socket: Path): AgentTransport = error("unexpected unix socket call")
            override fun sshPipe(pipeName: String): AgentTransport {
                capturedPipe = pipeName
                return object : AgentTransport {
                    override fun serve() {
                        served = true
                    }

                    override fun close() {
                        closed = true
                    }
                }
            }

            override val git = GitCredentialHelper(object : GitBindings {
                override fun get(destination: GitDestination, username: String?) = GitCredential("", "")
                override fun store(destination: GitDestination, credential: GitCredential) = Unit
                override fun erase(destination: GitDestination, username: String?) = Unit
            })
            override val mcp = McpService(McpPolicy(false, emptySet()), "cli", { false }, { false }, AuditTrail())
        }

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val cli = PassVaultCli(session, output = PrintStream(out), errors = PrintStream(err))
        val rc = cli.execute(listOf("ssh-agent", "--pipe", """\\.\pipe\openssh-ssh-agent"""))
        assertEquals(0, rc)
        assertEquals("""\\.\pipe\openssh-ssh-agent""", capturedPipe)
        assertEquals(true, served)
        assertEquals(true, closed)

        // Reject --json or missing pipe argument.
        assertEquals(2, cli.execute(listOf("ssh-agent", "--pipe")))
        assertEquals(2, cli.execute(listOf("--json", "ssh-agent", "--pipe", """\\.\pipe\openssh-ssh-agent""")))
    }
}
