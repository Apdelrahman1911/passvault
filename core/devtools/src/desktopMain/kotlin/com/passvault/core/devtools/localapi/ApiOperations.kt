package com.passvault.core.devtools.localapi

import com.passvault.core.devtools.AuditEvent
import com.passvault.core.devtools.AuditTrail
import com.passvault.core.devtools.parseBoundedJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Clock
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Fixed operations are enrolled by the trusted broker. Callers cannot supply a command, destination or free text. */
data class OperationScope(
    val client: String, val vault: String, val item: String, val operation: String, val field: String?,
)

class ApprovedOperation(
    val scope: OperationScope,
    val approve: () -> Boolean,
    val execute: () -> CharArray?,
)

private class Pending(val client: String, val tokenHash: TokenDigest, var expires: Long) {
    var task: java.util.concurrent.Future<*>? = null
    var done = false
    var success = false
    var value: CharArray? = null
}

internal class ApiOperations(private val clock: Clock, private val audit: AuditTrail) {
    private val brokerProfiles = mutableListOf<BrokerOperation>()
    private val profiles = mutableMapOf<OperationScope, ApprovedOperation>()
    private val pending = mutableMapOf<String, Pending>()
    private val consumed = mutableMapOf<Pair<String, String>, Long>()
    private val uses = mutableMapOf<String, ArrayDeque<Long>>()
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(16)) {
        Thread(it, "passvault-approval").apply { isDaemon = true }
    }

    @Synchronized
    fun enroll(profile: ApprovedOperation) {
        val scope = profile.scope
        require(scope.operation in setOf("run_with_secret", "sign_ssh", "generate_totp_or_password", "read_field"))
        val fieldAllowed = if (scope.operation == "read_field") scope.field in setOf("password", "api_token")
            else scope.field == null
        require(fieldAllowed)
        require(scope !in profiles)
        profiles[scope] = profile
    }

    @Synchronized
    fun enroll(profile: BrokerOperation) {
        require(BROKER_ID.matches(profile.client) && BROKER_ID.matches(profile.vault))
        require(profile.binding.keys == profile.kind.bindingKeys())
        require(brokerProfiles.none { it.sameScope(profile) })
        brokerProfiles.add(profile)
    }

    @Synchronized
    fun capabilities(session: Session, body: String): Pair<Int, String> {
        val args = parseBoundedJson(body)
        require(args.keys == setOf("vaultId"))
        if (args.string("vaultId") != session.vault) return 403 to ""
        val profiles = brokerProfiles.filter { it.client == session.client && it.vault == session.vault }
        fun itemBindings(kind: BrokerOperationKind) = profiles.filter {
            it.kind == kind && it.binding.string("item") in session.items
        }.map { it.binding }
        return 200 to buildJsonObject {
            put("operations", JsonArray(profiles.map { JsonPrimitive(it.kind.route) }.distinct()))
            put("mcp", JsonArray(itemBindings(BrokerOperationKind.MCP_CALL)))
            put("fields", JsonArray(itemBindings(BrokerOperationKind.FIELD)))
        }.toString()
    }

    @Synchronized
    @Suppress("ReturnCount") // Every scope failure stops before scheduling approval.
    fun submit(kind: BrokerOperationKind, session: Session, tokenHash: TokenDigest, body: String): Pair<Int, String> {
        val args = parseBoundedJson(body)
        require(args.keys == setOf("vaultId", "operationId", "arguments"))
        if (args.string("vaultId") != session.vault) return 403 to ""
        val id = UUID.fromString(args.string("operationId")).toString()
        val parameters = args.getValue("arguments").jsonObject
        val profile = matchProfile(kind, session, parameters) ?: return 403 to ""
        val effective = JsonObject(parameters + profile.binding)
        val request = BrokerOperationRequest(session.client, session.vault, session.items.toList(), kind, effective)
        if ("item" in effective && effective.string("item") !in request.allowedItems) return 403 to ""
        request.validate()
        return schedule(session.client, tokenHash, id, session.expires, profile.approve.bind(request), true) {
            profile.execute(request)?.let { response ->
                validateResult(request, response)
                response.toString().takeIf { it.encodeToByteArray().size <= 30_000 }?.toCharArray()
            }
        }
    }

    private fun matchProfile(kind: BrokerOperationKind, session: Session, arguments: JsonObject): BrokerOperation? {
        val binding = BrokerOperation.scopeFor(kind, arguments)
        val inferAccount = kind == BrokerOperationKind.GIT && binding["username"] == JsonNull &&
            binding.string("action") in setOf("get", "erase")
        return brokerProfiles.singleOrNull { profile ->
            profile.client == session.client && profile.vault == session.vault && profile.kind == kind &&
                if (inferAccount) profile.binding - "username" == binding - "username" else profile.binding == binding
        }
    }

    @Synchronized
    fun submit(session: Session, tokenHash: TokenDigest, body: String): Pair<Int, String> {
        val args = parseBoundedJson(body)
        require(args.keys == setOf("vaultId", "operation", "itemId", "parameters"))
        val parameters = args.getValue("parameters").jsonObject
        val op = args.string("operation")
        val fields = if (op == "read_field") setOf("operationId", "fieldId") else setOf("operationId")
        require(parameters.keys == fields)
        val field = if (op == "read_field") parameters.string("fieldId") else null
        val scope = OperationScope(session.client, args.string("vaultId"), args.string("itemId"), op, field)
        val operationId = UUID.fromString(parameters.string("operationId")).toString()
        val profile = profiles[scope]?.takeIf { scope.vault == session.vault && scope.item in session.items }
        return if (profile == null) 403 to "" else schedule(
            scope.client, tokenHash, operationId, session.expires, profile.approve,
            scope.operation in setOf("read_field", "sign_ssh"), profile.execute,
        )
    }

    private fun schedule(
        client: String, tokenHash: TokenDigest, operationId: String, expires: Long,
        approve: () -> Boolean, returnsValue: Boolean, operation: () -> CharArray?,
    ): Pair<Int, String> {
        val now = clock.instant().epochSecond
        cleanup(now)
        val key = client to operationId
        val times = uses.getOrPut(client) { ArrayDeque() }
        while (times.isNotEmpty() && times.first() <= now - 60) times.removeFirst()
        return when {
            key in consumed -> 409 to ""
            times.size >= 5 || worker.queue.remainingCapacity() == 0 ||
                pending.values.any { it.client == client && !it.done } -> 429 to ""
            else -> {
                val id = UUID.randomUUID().toString()
                val record = Pending(client, tokenHash, minOf(now + 60, expires))
                pending[id] = record
                consumed[key] = now + 300
                times.addLast(now)
                record.task = worker.submit { execute(id, record, approve, returnsValue, operation) }
                202 to buildJsonObject { put("requestId", id); put("expiresAt", record.expires) }.toString()
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Broker callbacks may fail. Never expose their messages to the caller.
    private fun execute(
        id: String,
        record: Pending,
        approve: () -> Boolean,
        returnsValue: Boolean,
        operation: () -> CharArray?,
    ) {
        try {
            val active = synchronized(this) { pending[id] === record && clock.instant().epochSecond < record.expires }
            val approved = active && approve()
            val permitted = synchronized(this) {
                pending[id] === record && approved && clock.instant().epochSecond < record.expires
            }
            if (permitted) {
                audit.record(AuditEvent.API, true)
                val value = operation()
                synchronized(this) {
                    if (returnsValue && pending[id] === record && clock.instant().epochSecond < record.expires) {
                        record.value = value
                    } else {
                        value?.fill('\u0000')
                    }
                    record.success = !returnsValue || record.value != null
                }
            }
        } catch (_: Exception) {
            record.success = false
        } finally {
            synchronized(this) {
                record.done = true
                record.expires = minOf(record.expires, clock.instant().epochSecond + 30)
                audit.record(AuditEvent.API, record.success)
            }
        }
    }

    @Synchronized
    fun result(tokenHash: TokenDigest, body: String): Pair<Int, String> {
        val args = parseBoundedJson(body)
        require(args.keys == setOf("requestId"))
        cleanup(clock.instant().epochSecond)
        val id = args.string("requestId")
        val record = pending[id]?.takeIf { it.tokenHash == tokenHash }
        return when {
            record == null -> 404 to ""
            !record.done -> 202 to """{"status":"pending"}"""
            else -> {
                pending.remove(id)
                try {
                    if (record.success) 200 to buildJsonObject {
                        put("status", "completed")
                        record.value?.let { put("value", it.concatToString()) }
                    }.toString() else 403 to ""
                } finally {
                    record.value?.fill('\u0000')
                }
            }
        }
    }

    @Synchronized
    fun revoke(tokenHash: TokenDigest) = discard { it.tokenHash == tokenHash }

    @Synchronized
    fun revokeClient(client: String) {
        discard { it.client == client }
        profiles.keys.removeIf { it.client == client }
        brokerProfiles.removeIf { it.client == client }
        consumed.keys.removeIf { it.first == client }
        uses.remove(client)
    }

    @Synchronized
    fun close() {
        discard { true }
        profiles.clear()
        brokerProfiles.clear()
        worker.shutdownNow()
    }

    private fun cleanup(now: Long) {
        discard { it.expires <= now }
        consumed.entries.removeIf { it.value <= now }
    }

    private fun discard(predicate: (Pending) -> Boolean) {
        pending.entries.removeIf {
            val remove = predicate(it.value)
            if (remove) {
                it.value.task?.cancel(true)
                it.value.value?.fill('\u0000')
            }
            remove
        }
    }
}

internal fun JsonObject.string(key: String): String {
    val value = get(key) as? JsonPrimitive
    require(value != null && value.isString)
    return value.content
}

private fun BrokerOperation.sameScope(other: BrokerOperation) =
    client == other.client && vault == other.vault && kind == other.kind && binding == other.binding

private fun ((BrokerOperationRequest) -> Boolean).bind(request: BrokerOperationRequest): () -> Boolean =
    { this(request) }

private fun validateResult(request: BrokerOperationRequest, response: JsonObject) {
    when (request.kind) {
        BrokerOperationKind.SEARCH, BrokerOperationKind.EXPIRATIONS ->
            require(response.keys == setOf("items") && (response.getValue("items") as JsonArray).all {
                it is JsonPrimitive && it.isString && it.content in request.allowedItems
            })
        BrokerOperationKind.FIELD, BrokerOperationKind.TOTP -> {
            require(response.keys == setOf("value"))
            val value = response.string("value")
            if (request.kind == BrokerOperationKind.TOTP) require(value.matches(Regex("[0-9]{6,10}")))
        }
        BrokerOperationKind.GIT -> validateGitResult(request, response)
        BrokerOperationKind.ENV_RESOLVE -> {
            require(response.keys == request.arguments.getValue("references").jsonObject.keys)
            response.keys.forEach { require(response.string(it).length in 1..16384) }
        }
        BrokerOperationKind.SSH_LIST -> validateSshIdentities(response)
        BrokerOperationKind.SSH_SIGN -> {
            require(response.keys == setOf("signature"))
            require(decodeBrokerBase64(response.string("signature")).size == 64)
        }
        BrokerOperationKind.MCP_CALL -> require(response.isEmpty())
    }
}

private fun validateGitResult(request: BrokerOperationRequest, response: JsonObject) {
    if (request.arguments.string("action") == "get") {
        require(response.keys == setOf("username", "password"))
        require(response.string("username") == request.arguments.string("username"))
        require(response.string("password").none(Char::isISOControl))
    } else require(response.isEmpty())
}

private fun validateSshIdentities(response: JsonObject) {
    require(response.keys == setOf("keys"))
    val keys = response.getValue("keys") as JsonArray
    require(keys.size <= 20)
    keys.forEach {
        val key = it.jsonObject
        require(key.keys == setOf("key", "comment"))
        require(decodeBrokerBase64(key.string("key")).size in 1..1024)
        val comment = key.string("comment")
        require(comment.length <= 256 && comment.all { c -> c in ' '..'~' })
    }
}
