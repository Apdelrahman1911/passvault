package com.passvault.core.devtools

import com.passvault.core.devtools.mcp.Grant
import com.passvault.core.devtools.mcp.McpPolicy
import com.passvault.core.devtools.mcp.McpService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import javax.crypto.KeyGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class McpLifecycleTest {
    @Test
    fun negotiatesTwoVersionsAndWritesNoNotificationFrame() {
        val versions = listOf("2024-11-05" to "2024-11-05", "2025-11-25" to "2025-11-25",
            "unknown" to "2025-11-25")
        for ((offered, accepted) in versions) {
            val tool = "list_redacted_metadata"
            val grant = Grant("client", "vault", "item", tool)
            val service = McpService(McpPolicy(true, setOf(grant)), "client", { false }, { it == grant }, AuditTrail())
            val bytes = ByteArrayOutputStream()
            PrintStream(bytes).use { output ->
                fun send(message: String) = service.serve("$message\n".byteInputStream(), output)
                send("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"$offered"}}""")
                val before = bytes.size()
                send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
                send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":1}}""")
                assertEquals(before, bytes.size())
                send("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
                send(
                    """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":""" +
                        """{"name":"$tool","arguments":{"vault":"vault","item":"item"}}}""",
                )
            }
            val frames = bytes.toString().lineSequence().filter(String::isNotBlank)
                .map { Json.parseToJsonElement(it).jsonObject.getValue("result").jsonObject }.toList()
            assertEquals(3, frames.size)
            assertEquals(accepted, frames[0].getValue("protocolVersion").jsonPrimitive.content)
            val schema = frames[1].getValue("tools").jsonArray.single().jsonObject.getValue("inputSchema").jsonObject
            val required = schema.getValue("required").jsonArray.map { it.jsonPrimitive.content }
            assertEquals(listOf("vault", "item"), required)
            assertEquals("item", frames[2].getValue("content").jsonArray.single().jsonObject
                .getValue("text").jsonPrimitive.content)
        }
    }

    @Test
    fun auditRestartsFromAnAuthenticatedPrivateFileAndRejectsTampering() {
        val dir = Files.createTempDirectory("pv-audit")
        try {
            val path = dir.resolve("audit.jsonl")
            val key = KeyGenerator.getInstance("HmacSHA256").generateKey()
            FileAuditTrail(path, key).record(AuditEvent.API, true)
            val restarted = FileAuditTrail(path, key)
            restarted.record(AuditEvent.SSH, false)
            val entries = restarted.snapshot()
            assertEquals(listOf(0L, 1L), entries.map { it.index })
            assertTrue(restarted.verify(entries))
            if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(path))
            }
            Files.writeString(path, Files.readString(path).replace("\"allowed\":false", "\"allowed\":true"))
            assertFails { FileAuditTrail(path, key) }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
