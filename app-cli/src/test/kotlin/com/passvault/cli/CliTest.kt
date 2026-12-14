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
        var rawApproved = false
        val session = object : CliSession {
            override fun canRead(ref: FieldRef) = ref == FieldRef("v", "i", "f")
            override fun resolve(ref: FieldRef): CharArray {
                assertEquals(FieldRef("v", "i", "f"), ref)
                secret = value.toCharArray()
                return secret
            }
            override fun approve(command: List<String>, references: Map<String, FieldRef>) = true
            override fun approveRawOutput(command: List<String>, references: Map<String, FieldRef>) = rawApproved
            override fun list(vault: String?, type: String?) = emptyList<String>()
            override fun expirationCheck() = emptyList<String>()
            override fun ssh(socket: Path) = error("disabled")
            override val mcp get() = error("disabled")
            override val git get() = error("disabled")
        }
        val capture = ByteArrayOutputStream()
        val cli = PassVaultCli(session, output = PrintStream(capture))
        val javaBin = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "java.exe" else "java"
        val java = Path.of(System.getProperty("java.home"), "bin", javaBin).toString()
        val probe = EnvironmentProbe::class.java
        val classes = Path.of(probe.protectionDomain.codeSource.location.toURI()).toString()
        for (flags in listOf(emptyList(), listOf("--mask-secrets"), listOf("--allow-raw-secret-output"))) {
            capture.reset()
            val command = listOf("run", "--env", "TOKEN=pv://v/i/f") + flags +
                listOf("--", java, "-cp", classes, probe.name)
            if ("--allow-raw-secret-output" in flags) {
                assertEquals(4, cli.execute(command))
                assertEquals("", capture.toString())
                rawApproved = true
            }
            assertEquals(0, cli.execute(command))
            val expected = if ("--allow-raw-secret-output" in flags) value else "[REDACTED]"
            assertEquals(expected + System.lineSeparator() + expected, capture.toString())
            assertTrue(secret.all { it == '\u0000' })
        }
        val denied = listOf("run", "--env", "TOKEN=pv://v/other/f", "--", java)
        assertEquals(4, cli.execute(denied))
        assertEquals(0, cli.execute(listOf("get", "pv://v/i", "--field", "f")))
        assertEquals(4, cli.execute(listOf("get", "pv://v/other", "--field", "f")))
        assertTrue(secret.all { it == '\u0000' })
    }

    @Test
    fun secretArgumentsAreRejectedWithoutEchoingTheirValues() {
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val cli = PassVaultCli(output = PrintStream(stdout), errors = PrintStream(stderr))
        val canary = "synthetic-argument-canary"
        for (format in listOf(emptyList(), listOf("--json"))) {
            assertEquals(2, cli.execute(listOf("generate", "--password", canary) + format))
            assertTrue(canary !in stdout.toString() && canary !in stderr.toString())
        }
    }

    @Test
    fun unavailableSessionDeniesPrivilegedCommands() {
        assertEquals(4, PassVaultCli().execute(listOf("mcp-serve")))
        assertEquals(4, PassVaultCli().execute(listOf("ssh-agent", "--socket", "/tmp/missing")))
    }
}
