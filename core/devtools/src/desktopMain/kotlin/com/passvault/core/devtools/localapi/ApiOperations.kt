package com.passvault.core.devtools.localapi

import com.passvault.core.devtools.AuditEvent
import com.passvault.core.devtools.AuditTrail
import com.passvault.core.devtools.parseBoundedJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Clock
import java.util.UUID
import java.util.concurrent.Executors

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
    private val profiles = mutableMapOf<OperationScope, ApprovedOperation>()
    private val pending = mutableMapOf<String, Pending>()
    private val consumed = mutableMapOf<Pair<String, String>, Long>()
    private val uses = mutableMapOf<String, ArrayDeque<Long>>()
    private val worker = Executors.newSingleThreadExecutor()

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
        return if (profile == null) 403 to "" else schedule(profile, tokenHash, operationId, session.expires)
    }

    private fun schedule(
        profile: ApprovedOperation, tokenHash: TokenDigest, operationId: String, expires: Long,
    ): Pair<Int, String> {
        val now = clock.instant().epochSecond
        cleanup(now)
        val client = profile.scope.client
        val key = client to operationId
        val times = uses.getOrPut(client) { ArrayDeque() }
        while (times.isNotEmpty() && times.first() <= now - 60) times.removeFirst()
        return when {
            key in consumed -> 409 to ""
            times.size >= 5 || pending.values.any { it.client == client && !it.done } -> 429 to ""
            else -> {
                val id = UUID.randomUUID().toString()
                val record = Pending(client, tokenHash, minOf(now + 60, expires))
                pending[id] = record
                consumed[key] = now + 300
                times.addLast(now)
                record.task = worker.submit { execute(id, profile, record) }
                202 to buildJsonObject { put("requestId", id); put("expiresAt", record.expires) }.toString()
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Broker callbacks may fail. Never expose their messages to the caller.
    private fun execute(id: String, profile: ApprovedOperation, record: Pending) {
        try {
            val approved = profile.approve()
            val permitted = synchronized(this) {
                pending[id] === record && approved && clock.instant().epochSecond < record.expires
            }
            if (permitted) {
                audit.record(AuditEvent.API, true)
                val value = profile.execute()
                synchronized(this) {
                    val returnsValue = profile.scope.operation in setOf("read_field", "sign_ssh")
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
    fun close() {
        discard { true }
        profiles.clear()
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

private fun JsonObject.string(key: String): String {
    val value = get(key) as? JsonPrimitive
    require(value != null && value.isString)
    return value.content
}
