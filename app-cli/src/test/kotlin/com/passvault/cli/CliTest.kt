package com.passvault.cli

import com.passvault.core.devtools.env.FieldRef
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CliTest {
    @Test
    fun childReceivesOnlyResolvedValueAndOutputIsMasked() {
        val value = "synthetic-canary"
        var secret = value.toCharArray()
        val session = object : CliSession {
            override fun canRead(ref: FieldRef) = ref == FieldRef("v", "i", "f")
            override fun resolve(ref: FieldRef): CharArray {
                assertEquals(FieldRef("v", "i", "f"), ref)
                secret = value.toCharArray()
                return secret
            }
            override fun approve(command: List<String>, references: Map<String, FieldRef>) = true
            override fun list(vault: String?, type: String?) = emptyList<String>()
            override fun expirationCheck() = emptyList<String>()
            override fun ssh(socket: Path) = error("disabled")
            override val mcp get() = error("disabled")
            override val git get() = error("disabled")
        }
        val capture = ByteArrayOutputStream()
        val cli = PassVaultCli(session, output = PrintStream(capture))
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val probe = EnvironmentProbe::class.java
        val classes = Path.of(probe.protectionDomain.codeSource.location.toURI()).toString()
        for (flags in listOf(emptyList(), listOf("--mask-secrets"), listOf("--allow-raw-secret-output"))) {
            capture.reset()
            val command = listOf("run", "--env", "TOKEN=pv://v/i/f") + flags +
                listOf("--", java, "-cp", classes, probe.name)
            assertEquals(0, cli.execute(command))
            val expected = if ("--allow-raw-secret-output" in flags) value else "[REDACTED]"
            assertEquals(expected + System.lineSeparator() + expected, capture.toString())
            assertTrue(secret.all { it == '\u0000' })
        }
        assertEquals(0, cli.execute(listOf("get", "pv://v/i", "--field", "f")))
        assertEquals(4, cli.execute(listOf("get", "pv://v/other", "--field", "f")))
        assertTrue(secret.all { it == '\u0000' })
    }

    @Test
    fun unavailableSessionDeniesPrivilegedCommands() {
        assertEquals(3, PassVaultCli().execute(listOf("mcp-serve")))
        assertEquals(3, PassVaultCli().execute(listOf("ssh-agent", "--socket", "/tmp/missing")))
    }
}
