package com.passvault.desktop.provider

import com.passvault.core.crypto.PasswordGenerator
import com.passvault.core.security.ClipboardService
import com.passvault.desktop.DesktopDialogText
import com.passvault.provider.CandidateQuery
import com.passvault.provider.ProviderContext
import com.passvault.provider.RequestedField
import com.passvault.provider.Target
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class DesktopRequests(
    private val generator: PasswordGenerator,
    private val clipboard: ClipboardService?,
    private val clearAfterSeconds: suspend () -> Int,
    private val approve: (String) -> Boolean,
    private val select: (String, List<String>) -> Int?,
    private val passkeys: ((String) -> DesktopPasskeys?) = { null },
    private val verify: suspend (String) -> Boolean = { false },
    private val dialogText: () -> DesktopDialogText = { DesktopDialogText() },
) {
    private val cursors = linkedMapOf<String, Cursor>()
    private val ceremonies = mutableSetOf<Long>()

    suspend fun serve(
        receive: () -> String, output: OutputStream, session: NativeSession, binding: DesktopBrokerSessions.Binding,
    ) {
        repeat(1 shl 20) {
            val envelope = parse(receive())
            require(envelope.keys == setOf("type", "data") && envelope.requiredString("type") == "frame")
            val frame = envelope.getValue("data").jsonObject
            require(frame.keys == setOf("seq", "data"))
            val plain = session.open(NativeFrame(frame.requiredString("seq"), frame.requiredString("data")))
            val request = try {
                parse(plain.decodeToString(throwOnInvalidSequence = true))
            } finally {
                plain.fill(0)
            }
            val id = request.requiredString("id")
            require(UUID.fromString(id).toString() == id)
            val result = runCatching { dispatch(request, binding) }
            (result.exceptionOrNull() as? CancellationException)?.let { throw it }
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

    @Suppress("CyclomaticComplexMethod") // Each branch handles one native protocol verb.
    internal suspend fun dispatch(request: JsonObject, binding: DesktopBrokerSessions.Binding): JsonElement {
        check(binding.isCurrent())
        val verb = request.requiredString("verb")
        if (verb == "status") return buildJsonObject { put("locked", false) }
        val call = BrowserCall(request, binding, binding.select(request.optionalString("vault").orEmpty()))
        val result = when (verb) {
            "list", "candidates" -> list(call)
            "fill", "resolve", "otp" -> resolve(call)
            "copySecret" -> copySecret(call)
            "save", "proposeSave" -> propose(call)
            "commitSave" -> commit(call)
            "generate" -> {
                call.confirm("Generate a password?", "هل تريد إنشاء كلمة مرور؟")
                JsonPrimitive(generator.generate().getOrThrow())
            }
            "passkeyList", "passkeyCreate", "passkeyGet" -> passkey(call, verb)
            "cancel" -> {
                binding.revokeLeases()
                cursors.clear()
                JsonNull
            }
            else -> error("Unknown request")
        }
        call.requireCurrent()
        return result
    }

    private suspend fun list(call: BrowserCall): JsonObject {
        val request = call.request
        val query = CandidateQuery(
            search = request.optionalString("searchQuery").orEmpty().trim(),
            limit = request["limit"]?.jsonPrimitive?.also { require(!it.isString) }?.int ?: 20,
            favoritesOnly = request["favoritesOnly"]?.jsonPrimitive?.also { require(!it.isString) }?.boolean ?: false,
        )
        require(query.search.length <= 256 && query.limit in 1..50)
        val pageQuery = request.optionalString("cursor")?.let { token ->
            val cursor = requireNotNull(cursors[token])
            require(cursor.context == call.context && cursor.query == query && !cursor.expired())
            query.copy(after = cursor.after)
        } ?: query
        val page = call.vault.port.page(call.context, fields.values.toSet(), pageQuery)
        val next = page.next?.let { storeCursor(Cursor(call.context, query, it)) }
        val vaults = call.binding.available()
        return buildJsonObject {
            put("vault", call.vault.id)
            put("vaults", buildJsonArray {
                vaults.forEach { vault ->
                    add(buildJsonObject { put("id", vault.id); put("name", vault.name.take(256)) })
                }
            })
            put("items", buildJsonArray {
                page.items.forEach {
                    add(buildJsonObject {
                        put("handle", it.handle)
                        put("selectionId", it.selectionId)
                        // Leave room for worst-case UTF-8 and JSON expansion inside the encrypted frame.
                        put("title", it.title.filterNot(Char::isISOControl).take(96))
                        put("username", it.maskedUser.take(96))
                        put("favorite", it.favorite)
                    })
                }
            })
            put("nextCursor", next)
            put("capabilities", buildJsonObject {
                put("candidatePaging", true)
                put("copySecret", clipboard != null)
                put("passkeys", passkeys(call.vault.id) != null)
            })
        }
    }

    private suspend fun resolve(call: BrowserCall): JsonObject {
        val request = call.request
        val otp = request.requiredString("verb") == "otp"
        val names = if (otp) listOf("totp") else request.getValue("fields").jsonArray.map {
            it.jsonPrimitive.also { field -> require(field.isString) }.content
        }
        val action = request.optionalString("action") ?: if (otp) "display" else "fill"
        require(action == "fill" || (action == "display" && names == listOf("totp")))
        val selected = names.map { fields.getValue(it) }.toSet()
        require(selected.isNotEmpty() && selected.size == names.size)
        val labels = names.map { call.text.fieldLabel(it) }.joinToString(", ")
        if (action == "fill") call.confirm("Fill $labels on this site?", "هل تريد تعبئة $labels في هذا الموقع؟")
        else call.confirm("Show a one-time code?", "هل تريد عرض رمز لمرة واحدة؟")
        return call.vault.port.resolve(call.context, request.requiredString("handle"), selected).use { result ->
            buildJsonObject {
                for (name in names) result.values[fields[name]]?.let { put(name, it.concatToString()) }
                result.expiresAt?.let { put("expiresAt", it) }
            }
        }
    }

    private suspend fun copySecret(call: BrowserCall): JsonObject {
        val destination = requireNotNull(clipboard)
        val seconds = clearAfterSeconds()
        require(seconds in 5..300)
        call.confirm("Copy this password to the clipboard?", "هل تريد نسخ كلمة المرور هذه إلى الحافظة؟")
        val fields = setOf(RequestedField.PASSWORD)
        val handle = call.request.requiredString("handle")
        call.vault.port.resolve(call.context, handle, fields).use { result ->
            val password = result.values.getValue(RequestedField.PASSWORD)
            call.requireCurrent()
            try {
                destination.copySensitive(password.concatToString(), seconds * 1000L)
                call.requireCurrent()
            } finally {
                withContext(NonCancellable) {
                    if (!call.isCurrent()) destination.clear()
                }
            }
        }
        return buildJsonObject {
            put("copied", true)
            put("clearAfterSeconds", seconds)
        }
    }

    private suspend fun propose(call: BrowserCall): JsonElement {
        val data = call.request.getValue("value").jsonObject
        val intent = data.requiredString("intent")
        require(intent in setOf("save", "create", "update"))
        val updating = intent == "update"
        val selected = if (updating) selectUpdate(call) else null
        val stageOnly = call.request.requiredString("verb") == "proposeSave"
        if (!stageOnly) call.confirm("Save this login in PassVault?", "هل تريد حفظ بيانات الدخول في باس فولت؟")
        val username = data.requiredString("username").toCharArray()
        val password = data.requiredString("password").toCharArray()
        val handle = try {
            call.vault.port.propose(call.context, username, password, selected)
        } finally {
            username.fill('\u0000')
            password.fill('\u0000')
        } ?: return JsonNull
        return if (stageOnly) JsonPrimitive(handle) else {
            call.requireCurrent()
            call.vault.port.commit(call.context, handle)
            JsonNull
        }
    }

    private suspend fun commit(call: BrowserCall): JsonElement {
        call.confirm("Save this login in PassVault?", "هل تريد حفظ بيانات الدخول في باس فولت؟")
        call.vault.port.commit(call.context, call.request.requiredString("handle"))
        return JsonNull
    }

    private suspend fun selectUpdate(call: BrowserCall): String {
        val prompt = call.prompt("Choose the account to update", "اختر الحساب الذي تريد تحديثه")
        var after: String? = null
        while (true) {
            val page = call.vault.port.page(call.context, fields.values.toSet(), CandidateQuery(after = after))
            require(page.items.isNotEmpty())
            val labels = page.items.map { "${call.text.identifier(it.title)} · ${call.text.identifier(it.maskedUser)}" }
            val more = if (page.next != null) listOf(call.text.text("More accounts", "المزيد من الحسابات"))
                else emptyList()
            val index = requireNotNull(select(prompt, labels + more))
            call.requireCurrent()
            if (index < page.items.size) return page.items[index].handle
            after = requireNotNull(page.next)
        }
    }

    private suspend fun passkey(call: BrowserCall, verb: String): JsonObject {
        val authenticator = requireNotNull(passkeys(call.vault.id))
        val label: (Int) -> String = { call.text.text("Passkey $it", "مفتاح المرور $it") }
        if (verb == "passkeyList") {
            call.confirm("List passkeys for this site?", "هل تريد عرض مفاتيح المرور لهذا الموقع؟")
            return authenticator.list(call.context.target.value, call.request.requiredString("rpId"), label)
        }
        val create = verb == "passkeyCreate"
        val request = authenticator.parse(call.request, call.context.target.value, create)
        require(ceremonies.size < 1024 && ceremonies.add(request.id))
        val rp = call.text.identifier(request.ceremony.rpId)
        val message = if (create) call.prompt("Create a passkey for $rp?", "هل تريد إنشاء مفتاح مرور لـ $rp؟")
            else call.prompt("Use a passkey for $rp?", "هل تريد استخدام مفتاح مرور لـ $rp؟")
        require(verify(message))
        call.requireCurrent()
        return authenticator.perform(request, { labels ->
            select(call.prompt("Choose a passkey", "اختر مفتاح مرور"), labels)
        }, label)
    }

    private fun storeCursor(cursor: Cursor): String {
        cursors.values.removeAll { it.expired() }
        if (cursors.size >= 256) cursors.remove(cursors.keys.first())
        return UUID.randomUUID().toString().also { cursors[it] = cursor }
    }

    private inner class BrowserCall(
        val request: JsonObject, val binding: DesktopBrokerSessions.Binding, val vault: DesktopBrokerSessions.Vault,
    ) {
        val text = dialogText()
        val context = browserContext(request, binding.client, vault)

        fun prompt(english: String, arabic: String) =
            "${text.text(english, arabic)}\n${text.identifier(context.target.value)}\n" +
                text.identifier(request.requiredString("id"))

        suspend fun confirm(english: String, arabic: String) {
            require(approve(prompt(english, arabic)))
            requireCurrent()
        }

        suspend fun isCurrent() = binding.isCurrent() && vault.isCurrent()
        suspend fun requireCurrent() = check(isCurrent())
    }

    private class Cursor(val context: ProviderContext, val query: CandidateQuery, val after: String) {
        private val issued = System.nanoTime()
        fun expired() = System.nanoTime() - issued >= TimeUnit.MINUTES.toNanos(5)
    }

    private companion object {
        val fields = mapOf(
            "username" to RequestedField.USERNAME, "password" to RequestedField.PASSWORD, "totp" to RequestedField.OTP,
        )

        fun parse(json: String): JsonObject {
            NativeEnvelope.validateKeys(json, maxDepth = 8)
            return Json.parseToJsonElement(json).jsonObject
        }

        fun browserContext(request: JsonObject, client: String, vault: DesktopBrokerSessions.Vault): ProviderContext {
            val doc = request.getValue("context").jsonObject
            val origin = doc.requiredString("origin")
            require(origin.length <= 512 && Target.origin(origin) == origin)
            val frame = doc.getValue("frameId").jsonPrimitive
            val tab = doc.getValue("tabId").jsonPrimitive
            require(!frame.isString && frame.int == 0)
            require(!tab.isString && tab.int >= 0)
            require(doc.requiredString("documentToken").length in 1..256)
            val document = listOf("tabId", "frameId", "documentId", "documentToken").map { doc[it] ?: JsonNull }
            val binding = document + (doc["formToken"] ?: JsonNull)
            return ProviderContext(
                Target(origin, false), client, binding.toString(), vault.generation, vault.id, document.toString(),
            )
        }
    }
}

private fun JsonObject.optionalString(key: String): String? =
    get(key)?.takeUnless { it == JsonNull }?.let { requiredString(key) }

private fun DesktopDialogText.fieldLabel(field: String): String = when (field) {
    "username" -> text("username", "اسم المستخدم")
    "password" -> text("password", "كلمة المرور")
    else -> text("one-time code", "رمز لمرة واحدة")
}
