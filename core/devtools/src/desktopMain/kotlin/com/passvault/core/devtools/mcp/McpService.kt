package com.passvault.core.devtools.mcp

import com.passvault.core.devtools.AuditEvent
import com.passvault.core.devtools.AuditTrail
import com.passvault.core.devtools.parseBoundedJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.InputStream
import java.io.PrintStream
import java.time.Clock

/** One authenticated stdio channel. The broker supplies client identity, approval and pre-enrolled actions. */
class McpService(
    private val policy: McpPolicy,
    private val client: String,
    private val approve: (Grant) -> Boolean,
    private val perform: (Grant) -> Boolean,
    private val audit: AuditTrail,
    private val clock: Clock = Clock.systemUTC(),
) {
    private var negotiated = false
    private var initialized = false

    fun serve(input: InputStream, output: PrintStream) {
        check(policy.enabled && policy.tools(client).isNotEmpty())
        val stream = input.buffered()
        while (true) {
            val bytes = java.io.ByteArrayOutputStream()
            var next = stream.read()
            if (next < 0) return
            while (next >= 0 && next != 10 && bytes.size() <= 65536) {
                bytes.write(next)
                next = stream.read()
            }
            if (bytes.size() > 65536) {
                audit.record(AuditEvent.MCP, false)
                return
            }
            dispatch(bytes.toString(Charsets.UTF_8))?.let { response ->
                output.println(response)
                output.flush()
            }
        }
    }

    @Synchronized
    fun dispatch(line: String): JsonObject? {
        var id: JsonElement = JsonNull
        return try {
            require(line.length <= 65536)
            val rpc = parseBoundedJson(line)
            val method = rpc["method"] as? JsonPrimitive
            val valid = rpc["jsonrpc"] == JsonPrimitive("2.0") && method?.isString == true
            if ("id" !in rpc && valid) {
                if (rpc["method"] == JsonPrimitive("notifications/initialized") && negotiated) initialized = true
                return null
            }
            require(valid && rpc.keys.all { it in setOf("id", "method", "params", "jsonrpc") })
            id = requireNotNull(rpc["id"]).jsonPrimitive
            require(id != JsonNull && policy.tools(client).isNotEmpty())
            require(policy.budget.admit(client, clock.millis()))
            val result = route(rpc)
            audit.record(AuditEvent.MCP, true)
            envelope(id, "result", result)
        } catch (_: IllegalArgumentException) {
            audit.record(AuditEvent.MCP, false)
            envelope(id, "error", buildJsonObject { put("code", -32600); put("message", "Denied") })
        }
    }

    private fun route(rpc: JsonObject): JsonObject {
        val method = rpc["method"]?.jsonPrimitive?.content
        require(initialized || method in setOf("initialize", "ping"))
        return when (method) {
            "initialize" -> {
                require(!negotiated)
                val params = rpc["params"]?.jsonObject
                val offered = params?.get("protocolVersion")?.jsonPrimitive?.content
                val version = if (offered in supportedVersions) requireNotNull(offered) else supportedVersions.last()
                negotiated = true
                buildJsonObject {
                    put("protocolVersion", version)
                    put("capabilities", buildJsonObject { put("tools", JsonObject(emptyMap())) })
                    put("serverInfo", buildJsonObject { put("name", "PassVault"); put("version", "1") })
                }
            }
            "ping" -> buildJsonObject {}
            "tools/list" -> buildJsonObject {
                put("tools", JsonArray(policy.tools(client).map { name ->
                    buildJsonObject {
                        put("name", name)
                        put("inputSchema", toolSchema())
                    }
                }))
            }
            "tools/call" -> call(requireNotNull(rpc["params"]).jsonObject)
            else -> throw IllegalArgumentException("unknown method")
        }
    }

    private fun call(params: JsonObject): JsonObject {
        require(params.keys == setOf("name", "arguments"))
        val args = requireNotNull(params["arguments"]).jsonObject
        require(args.keys == setOf("vault", "item"))
        require((args.values + params.getValue("name")).all { it is JsonPrimitive && it.isString })
        val op = requireNotNull(params["name"]).jsonPrimitive.content
        val vault = args.getValue("vault").jsonPrimitive.content
        val grant = Grant(client, vault, args.getValue("item").jsonPrimitive.content, op)
        require(policy.permits(grant))
        val sensitive = op != "list_redacted_metadata"
        val started = clock.millis()
        require(policy.budget.begin(grant, started, sensitive))
        try {
            require(!sensitive || approve(grant))
            require(clock.millis() - started in 0..60_000 && policy.permits(grant))
            require(perform(grant))
        } finally {
            if (sensitive) policy.budget.finish(client)
        }
        val text = if (op == "list_redacted_metadata") grant.item else "completed"
        return buildJsonObject {
            put("content", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", text) })))
        }
    }

    private fun toolSchema() = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            for (name in listOf("vault", "item")) put(name, buildJsonObject {
                put("type", "string")
                put("pattern", "^[A-Za-z0-9_-]{1,128}$")
            })
        })
        put("required", JsonArray(listOf(JsonPrimitive("vault"), JsonPrimitive("item"))))
        put("additionalProperties", false)
    }

    private companion object {
        val supportedVersions = listOf("2024-11-05", "2025-11-25")
    }

    private fun envelope(id: JsonElement, key: String, value: JsonElement) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put(key, value)
    }
}
