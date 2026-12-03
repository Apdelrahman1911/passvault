package com.passvault.desktop.provider

import com.passvault.core.crypto.PasswordGenerator
import com.passvault.provider.ProviderContext
import com.passvault.provider.ProviderPort
import com.passvault.provider.RequestedField
import com.passvault.provider.Target
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

internal class DesktopRequests(
    private val port: ProviderPort,
    private val generator: PasswordGenerator,
    private val approve: (String) -> Boolean,
    private val select: (String, List<String>) -> Int? = { _, _ -> null },
) {
    suspend fun serve(
        input: InputStream, output: OutputStream, session: NativeSession, binding: DesktopBrokerSessions.Binding,
    ) {
        val client = UUID.randomUUID().toString()
        repeat(1 shl 20) {
            val envelope = Json.parseToJsonElement(NativeEnvelope.read(input)).jsonObject
            require(envelope.keys == setOf("type", "data") && envelope.string("type") == "frame")
            val frame = envelope.getValue("data").jsonObject
            require(frame.keys == setOf("seq", "data"))
            val plain = session.open(NativeFrame(frame.string("seq"), frame.string("data")))
            val request = try {
                Json.parseToJsonElement(plain.decodeToString(throwOnInvalidSequence = true)).jsonObject
            } finally {
                plain.fill(0)
            }
            val id = request.string("id")
            require(UUID.fromString(id).toString() == id)
            val result = runCatching {
                check(binding.isCurrent())
                dispatch(request, client, binding.generation)
            }
            val locked = !binding.isCurrent()
            val reply = buildJsonObject {
                put("verb", if (locked) "locked" else "reply")
                if (!locked) {
                    put("id", id)
                    put("ok", result.isSuccess)
                    result.getOrNull()?.let { put("value", it) }
                }
            }.toString().encodeToByteArray()
            val sealed = try { session.seal(reply) } finally { reply.fill(0) }
            NativeEnvelope.write(output, """{"type":"frame","data":{"seq":"${sealed.seq}","data":"${sealed.data}"}}""")
            if (locked) return
        }
    }

    internal suspend fun dispatch(request: JsonObject, client: String, generation: String): JsonElement {
        check(port.session() == generation)
        val verb = request.string("verb")
        if (verb == "status") return buildJsonObject { put("locked", false) }
        val doc = request.getValue("context").jsonObject
        val origin = doc.string("origin")
        require(Target.origin(origin) == origin && doc.getValue("frameId").jsonPrimitive.int == 0)
        require(doc.getValue("tabId").jsonPrimitive.int >= 0 && doc.string("documentToken").isNotBlank())
        val binding = listOf("tabId", "frameId", "documentId", "documentToken", "formToken").map { doc[it] ?: JsonNull }
        val context = ProviderContext(Target(origin, false), client, binding.toString(), generation)
        val vault = port.vaultId()
        val selected = request["vault"]?.jsonPrimitive?.content.orEmpty()
        require(selected.isEmpty() || selected == vault)
        val prompt = "${request.string("id")}\n$origin"
        return when (verb) {
            "list", "candidates" -> list(context, vault)
            "fill", "resolve", "otp" -> resolve(context, request, prompt)
            "save", "proposeSave" -> propose(context, request, prompt)
            "commitSave" -> {
                require(approve("Save to PassVault?\n$prompt"))
                port.commit(context, request.string("handle"))
                JsonNull
            }
            "generate" -> {
                require(approve("Generate a password?\n$prompt"))
                JsonPrimitive(generator.generate().getOrThrow())
            }
            "cancel" -> { port.revoke(); JsonNull }
            else -> error("Unknown request")
        }
    }

    private suspend fun list(context: ProviderContext, vault: String): JsonObject {
        val choices = port.candidates(context, fields.values.toSet())
        return buildJsonObject {
            put("vault", vault)
            put("vaults", buildJsonArray { add(buildJsonObject { put("id", vault); put("name", "PassVault") }) })
            put("items", buildJsonArray {
                choices.forEach {
                    add(buildJsonObject {
                        put("handle", it.handle)
                        put("title", it.title)
                        put("username", it.maskedUser)
                        put("favorite", it.favorite)
                    })
                }
            })
        }
    }

    private suspend fun resolve(context: ProviderContext, request: JsonObject, prompt: String): JsonObject {
        val names = if (request.string("verb") == "otp") listOf("totp") else
            request.getValue("fields").jsonArray.map { it.jsonPrimitive.content }
        val action = request["action"]?.jsonPrimitive?.content ?: "display"
        require(action in setOf("fill", "copy", "display"))
        val selected = names.map { fields.getValue(it) }.toSet()
        require(approve("Allow $action of ${names.joinToString()}?\n$prompt"))
        return port.resolve(context, request.string("handle"), selected).use { result ->
            buildJsonObject {
                for (name in names) result.values[fields[name]]?.let { put(name, it.concatToString()) }
                result.expiresAt?.let { put("expiresAt", it) }
            }
        }
    }

    private suspend fun propose(context: ProviderContext, request: JsonObject, prompt: String): JsonElement {
        val data = request.getValue("value").jsonObject
        val username = data.string("username").toCharArray()
        val password = data.string("password").toCharArray()
        val handle = try {
            val selected = request["handle"]?.jsonPrimitive?.content ?: if (data.string("intent") == "update") {
                selectUpdate(context, prompt)
            } else null
            port.propose(context, username, password, selected)
        } finally {
            username.fill('\u0000')
            password.fill('\u0000')
        } ?: return JsonNull
        return if (request.string("verb") == "proposeSave") JsonPrimitive(handle) else {
            require(approve("Save ${data.string("username")} in PassVault?\n$prompt"))
            port.commit(context, handle)
            JsonNull
        }
    }

    private suspend fun selectUpdate(context: ProviderContext, prompt: String): String {
        val choices = port.candidates(context, fields.values.toSet())
        require(choices.isNotEmpty())
        val labels = choices.map { "${it.title} · ${it.maskedUser}" }
        val index = requireNotNull(select("Choose the account to update\n$prompt", labels))
        return choices[index].handle
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.also { require(it.isString) }.content

    private companion object {
        val fields = mapOf(
            "username" to RequestedField.USERNAME, "password" to RequestedField.PASSWORD, "totp" to RequestedField.OTP,
        )
    }
}
