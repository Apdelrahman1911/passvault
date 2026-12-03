package com.passvault.desktop

import com.passvault.core.database.dao.CredentialDao
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.devtools.devvault.certificateExpiry
import com.passvault.core.devtools.env.FieldRef
import com.passvault.core.devtools.localapi.BrokerOperationKind.ENV_RESOLVE
import com.passvault.core.devtools.localapi.BrokerOperationKind.EXPIRATIONS
import com.passvault.core.devtools.localapi.BrokerOperationKind.FIELD
import com.passvault.core.devtools.localapi.BrokerOperationKind.GIT
import com.passvault.core.devtools.localapi.BrokerOperationKind.MCP_CALL
import com.passvault.core.devtools.localapi.BrokerOperationKind.SEARCH
import com.passvault.core.devtools.localapi.BrokerOperationKind.SSH_LIST
import com.passvault.core.devtools.localapi.BrokerOperationKind.SSH_SIGN
import com.passvault.core.devtools.localapi.BrokerOperationKind.TOTP
import com.passvault.core.devtools.localapi.BrokerOperationRequest
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.core.otp.TotpService
import com.passvault.provider.ProviderWriter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock

/** Select explicit item bindings while enrolling. Resolve them again from the vault after each approval. */
internal class DesktopVaultOperations(
    credentials: CredentialRepository,
    items: VaultItemRepository,
    private val otp: TotpService,
    dao: CredentialDao,
    writer: ProviderWriter,
) {
    private val records = DesktopOperationRecords(credentials, items, dao, writer)

    suspend fun enroll(vault: String, ids: List<String>, environment: JsonObject?): List<DesktopOperation> {
        require(ids.size <= 20 && ids.distinct().size == ids.size)
        val bindings = ids.map { id ->
            requireNotNull(records.read(id) { record -> record.bindings(id) })
        }
        val targeted = bindings.flatMap { it.operations }
        val git = targeted.filter { it.kind == GIT }.groupBy { it.binding }.values.mapNotNull { it.singleOrNull() }
        val ssh = bindings.mapNotNull { it.sshKey }.toSet()
        return targeted.filterNot { it.kind == GIT } + git + general(ssh) +
            listOfNotNull(environment?.let { environment(vault, ids, it) })
    }

    private fun general(keys: Set<String>) = listOf(
        DesktopOperation(SEARCH, emptyBinding) { request, _ -> search(request) },
        DesktopOperation(EXPIRATIONS, emptyBinding) { request, _ -> expirations(request) },
        DesktopOperation(SSH_LIST, emptyBinding) { request, _ -> sshList(request, keys) },
    ) + keys.map { key ->
        DesktopOperation(SSH_SIGN, binding("key" to key)) { request, _ -> sshSign(request, key) }
    }

    private fun DesktopOperationRecord.bindings(id: String): ItemBindings {
        val key = sshIdentity(this)?.key
        val operations = fieldNames.map { name ->
            DesktopOperation(FIELD, binding("item" to id, "field" to name)) { _, _ ->
                records.read(id) { it.field(name)?.withExposed { chars -> value(chars.concatToString()) } }
            }
        } + totpOperations(id) + gitBindings(id) + listOf(
            DesktopOperation(MCP_CALL, binding("item" to id, "tool" to "list_redacted_metadata")) { _, _ ->
                records.read(id) { emptyBinding }
            },
        )
        return ItemBindings(operations, key)
    }

    private fun DesktopOperationRecord.totpOperations(id: String): List<DesktopOperation> {
        if (totp == null) return emptyList()
        return listOf(
            DesktopOperation(TOTP, binding("item" to id)) { _, _ ->
                records.read(id) { record ->
                    record.totp?.let { value(otp.generate(it, Clock.System.now()).getOrThrow().value) }
                }
            },
            DesktopOperation(MCP_CALL, binding("item" to id, "tool" to "generate_totp_or_password")) { _, _ ->
                records.read(id) { record ->
                    record.totp?.let { otp.generate(it, Clock.System.now()).getOrThrow(); emptyBinding }
                }
            },
        )
    }

    private fun DesktopOperationRecord.gitBindings(id: String): List<DesktopOperation> {
        val account = username?.withExposed(CharArray::concatToString)?.takeIf {
            it.isNotEmpty() && it.length <= 256 && it.none(Char::isISOControl)
        } ?: return emptyList()
        val destinations = urls.mapNotNull(::gitDestination).distinct()
        return destinations.flatMap { destination ->
            listOf("get", "store", "erase").map { action ->
                val binding = buildJsonObject {
                    put("action", action)
                    put("host", destination.host)
                    put("path", destination.path?.let(::JsonPrimitive) ?: JsonNull)
                    put("username", account)
                }
                DesktopOperation(GIT, binding) { request, current ->
                    records.git(id, destination, account, action, request.arguments, current)
                }
            }
        }
    }

    private suspend fun search(request: BrokerOperationRequest): JsonObject {
        val query = request.arguments.argument("query")
        return matchingIds(request) { record -> record.title.contains(query, ignoreCase = true) }
    }

    private suspend fun expirations(request: BrokerOperationRequest): JsonObject {
        val deadline = Clock.System.now().epochSeconds + 30 * 86_400
        return matchingIds(request) { record ->
            val itemExpiry = record.expiresSeconds
            val certificate = record.certificate?.let { runCatching { certificateExpiry(it) }.getOrNull() }
            listOfNotNull(itemExpiry, certificate).any { it <= deadline }
        }
    }

    private suspend fun matchingIds(
        request: BrokerOperationRequest, matches: (DesktopOperationRecord) -> Boolean,
    ): JsonObject {
        val selected = request.allowedItems.filter { id -> records.read(id, matches) == true }
        return buildJsonObject { put("items", JsonArray(selected.map(::JsonPrimitive))) }
    }

    private suspend fun sshList(request: BrokerOperationRequest, keys: Set<String>): JsonObject {
        val available = request.allowedItems.mapNotNull { id -> records.read(id, ::sshIdentity) }
            .filter { it.key in keys }.distinctBy { it.key }
        return buildJsonObject {
            put("keys", JsonArray(available.map { binding("key" to it.key, "comment" to it.comment) }))
        }
    }

    private suspend fun sshSign(request: BrokerOperationRequest, key: String): JsonObject? {
        val challenge = decodeSsh(request.arguments.argument("challenge"))
        return request.allowedItems.firstNotNullOfOrNull { id ->
            records.read(id) { record -> signSsh(record, key, challenge) }
        }?.let { binding("signature" to it) }
    }

    private fun environment(vault: String, ids: List<String>, arguments: JsonObject): DesktopOperation {
        require(arguments.keys == setOf("command", "references", "rawOutput"))
        val references = arguments.getValue("references").jsonObject
        require(references.isNotEmpty())
        val fields = references.keys.associateWith { name ->
            FieldRef.parse(references.argument(name)).also { require(it.vault == vault && it.item in ids) }
        }
        return DesktopOperation(ENV_RESOLVE, arguments) { _, _ ->
            val values = fields.mapValues { (_, field) ->
                val value = records.read(field.item) { it.field(field.field)?.withExposed(CharArray::concatToString) }
                requireNotNull(value)
            }
            JsonObject(values.mapValues { (_, value) -> JsonPrimitive(value) })
        }
    }

    private class ItemBindings(val operations: List<DesktopOperation>, val sshKey: String?)

    private companion object {
        val emptyBinding = JsonObject(emptyMap())
        fun binding(vararg fields: Pair<String, String>) =
            JsonObject(fields.toMap().mapValues { JsonPrimitive(it.value) })
        fun value(value: String) = binding("value" to value)
    }
}

internal fun JsonObject.argument(key: String) = (getValue(key) as JsonPrimitive).also { require(it.isString) }.content
