package com.passvault.core.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PrintStream
import java.net.InetAddress

/**
 * Stdio JSON-RPC 2.0 MCP server supporting protocol versions `2025-11-25` and `2024-11-05`.
 * Enforces frame size and JSON nesting depth bounds and never leaks secret material in errors.
 */
class McpJsonRpcServer(
    private val runtime: HeadlessVaultRuntime,
    private val tokenCharsProvider: () -> CharArray,
    private val serverVersion: String = "1.0.0",
    dnsResolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val dispatcher = McpToolDispatcher(runtime, tokenCharsProvider, dnsResolver)
    private var initialized = false

    suspend fun serve(input: InputStream, output: PrintStream) {
        while (true) {
            val line = readBoundedLine(input) ?: break
            if (line.isNotBlank()) {
                val response = handleLine(line)
                if (response != null) {
                    output.println(response.toString())
                    output.flush()
                }
            }
        }
    }

    internal suspend fun handleLine(line: String): JsonObject? {
        val request = parseJsonObject(line)
            ?: return errorResponse(JsonNull, ERR_PARSE, "Invalid JSON-RPC frame")
        val id = request["id"]
        val method = (request["method"] as? JsonPrimitive)?.content
        val version = (request["jsonrpc"] as? JsonPrimitive)?.content
        val validHeader = version == "2.0" && !method.isNullOrBlank()
        return if (!validHeader) {
            if (id == null) null else errorResponse(id, ERR_INVALID_REQUEST, "Invalid JSON-RPC 2.0 request")
        } else {
            dispatchMethod(id, method, request["params"] as? JsonObject ?: JsonObject(emptyMap()))
        }
    }

    @Suppress("TooGenericExceptionCaught") // Every failure at the JSON-RPC boundary must return a sanitized error.
    private suspend fun dispatchMethod(id: JsonElement?, method: String, params: JsonObject): JsonObject? {
        if (method == "notifications/initialized" || method.startsWith("notifications/")) {
            if (method == "notifications/initialized") initialized = true
            return null
        }
        return id?.let { replyId -> executeRequest(replyId, method, params) }
    }

    @Suppress("TooGenericExceptionCaught") // Every failure at the JSON-RPC boundary must return a sanitized error.
    private suspend fun executeRequest(replyId: JsonElement, method: String, params: JsonObject): JsonObject = try {
        when (method) {
            "initialize" -> okResponse(replyId, handleInitialize(params))
            "ping" -> okResponse(replyId, JsonObject(emptyMap()))
            "tools/list" -> okResponse(replyId, handleToolsList())
            "tools/call" -> okResponse(replyId, handleToolsCall(params))
            "resources/list" -> okResponse(replyId, handleResourcesList())
            "resources/read" -> okResponse(replyId, handleResourcesRead(params))
            else -> errorResponse(replyId, ERR_METHOD_NOT_FOUND, "Unknown MCP method: $method")
        }
    } catch (_: TimeoutCancellationException) {
        errorResponse(replyId, ERR_SERVER_ERROR, "Operation timed out")
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (auth: McpAuthException) {
        errorResponse(replyId, auth.code, auth.safeMessage)
    } catch (badArgs: IllegalArgumentException) {
        errorResponse(replyId, ERR_INVALID_PARAMS, sanitizeMessage(badArgs.message))
    } catch (_: IllegalStateException) {
        errorResponse(replyId, ERR_SERVER_ERROR, "Operation rejected by vault state")
    } catch (_: Exception) {
        errorResponse(replyId, ERR_SERVER_ERROR, "Internal PassVault MCP error")
    }

    private fun handleInitialize(params: JsonObject): JsonObject {
        val requested = (params["protocolVersion"] as? JsonPrimitive)?.content
        val negotiated = if (requested in SUPPORTED_PROTOCOLS) requireNotNull(requested) else DEFAULT_PROTOCOL
        initialized = true
        return buildJsonObject {
            put("protocolVersion", negotiated)
            put(
                "capabilities",
                buildJsonObject {
                    put("tools", buildJsonObject { put("listChanged", false) })
                    put("resources", buildJsonObject { put("subscribe", false); put("listChanged", false) })
                },
            )
            put(
                "serverInfo",
                buildJsonObject {
                    put("name", "PassVault")
                    put("version", serverVersion)
                },
            )
        }
    }

    private fun handleToolsList(): JsonObject = buildJsonObject {
        put("tools", buildJsonArray { McpToolRegistry.tools.forEach { add(it.toWireJson()) } })
    }

    private suspend fun handleToolsCall(params: JsonObject): JsonObject {
        val name = (params["name"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing tool name")
        val args = params["arguments"]?.jsonObject ?: JsonObject(emptyMap())
        val structured = dispatcher.callTool(name, args)
        return buildJsonObject {
            put(
                "content",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", structured.toString())
                        },
                    )
                },
            )
            put("structuredContent", structured)
            put("isError", false)
        }
    }

    private fun handleResourcesList(): JsonObject = buildJsonObject {
        put("resources", buildJsonArray { McpToolRegistry.resources.forEach { add(it.toWireJson()) } })
    }

    private suspend fun handleResourcesRead(params: JsonObject): JsonObject {
        val uri = (params["uri"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing resource URI")
        val body = dispatcher.readResource(uri)
        return buildJsonObject {
            put(
                "contents",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("uri", uri)
                            put("mimeType", "application/json")
                            put("text", body.toString())
                        },
                    )
                },
            )
        }
    }

    private fun parseJsonObject(line: String): JsonObject? = try {
        val parsed = json.parseToJsonElement(line)
        if (parsed is JsonObject && withinDepthLimit(parsed, 0)) parsed else null
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun withinDepthLimit(element: JsonElement, depth: Int): Boolean = when {
        depth > MAX_JSON_DEPTH -> false
        element is JsonObject -> element.values.all { withinDepthLimit(it, depth + 1) }
        element is JsonArray -> element.all { withinDepthLimit(it, depth + 1) }
        else -> true
    }

    private fun readBoundedLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        var b = input.read()
        var eof = b < 0
        while (!eof && b != '\n'.code) {
            if (buffer.size() < MAX_LINE_BYTES) buffer.write(b)
            b = input.read()
            eof = b < 0
        }
        return if (eof && buffer.size() == 0) {
            null
        } else {
            val bytes = buffer.toByteArray()
            try {
                if (bytes.size >= MAX_LINE_BYTES) "{" else bytes.decodeToString().trimEnd('\r')
            } finally {
                bytes.fill(0)
            }
        }
    }

    private fun okResponse(id: JsonElement, result: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }

    private fun errorResponse(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("error", buildJsonObject { put("code", code); put("message", message) })
    }

    private fun sanitizeMessage(raw: String?): String {
        val clean = raw?.take(MAX_ERROR_CHARS)?.replace(TOKEN_PATTERN, "[REDACTED]")
        return if (clean.isNullOrBlank()) "Invalid parameters" else clean
    }

    private companion object {
        const val DEFAULT_PROTOCOL = "2025-11-25"
        val SUPPORTED_PROTOCOLS = setOf("2025-11-25", "2024-11-05")
        const val MAX_LINE_BYTES = 2 * 1024 * 1024
        const val MAX_JSON_DEPTH = 64
        const val MAX_ERROR_CHARS = 240
        const val ERR_PARSE = -32700
        const val ERR_INVALID_REQUEST = -32600
        const val ERR_METHOD_NOT_FOUND = -32601
        const val ERR_INVALID_PARAMS = -32602
        const val ERR_SERVER_ERROR = -32000
        val TOKEN_PATTERN = Regex("pvm1_[A-Za-z0-9_-]+")
    }
}
