package com.passvault.desktop

import com.passvault.core.database.dao.CredentialDao
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.devtools.git.GitDestination
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.Credential
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.provider.ProviderWriter
import com.passvault.provider.Target
import com.passvault.provider.version
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

internal class DesktopOperationRecords(
    private val credentials: CredentialRepository,
    private val items: VaultItemRepository,
    private val dao: CredentialDao,
    private val writer: ProviderWriter,
) {
    suspend fun <T> read(id: String, action: (DesktopOperationRecord) -> T?): T? {
        val credential = credentials.getById(CredentialId(id)).getOrThrow()
        val item = if (credential == null) items.get(CredentialId(id)) else null
        return try {
            if (credential == null && item == null) null else action(DesktopOperationRecord(credential, item))
        } finally {
            credential?.clearSensitiveValues()
            item?.clearSensitiveValues()
        }
    }

    suspend fun git(
        id: String, destination: GitDestination, account: String, action: String, arguments: JsonObject,
        current: () -> Boolean,
    ): JsonObject? {
        val version = dao.version(id)
        val legacy = credentials.getById(CredentialId(id)).getOrThrow()
        val item = if (legacy == null) items.get(CredentialId(id)) else null
        val record = DesktopOperationRecord(legacy, item)
        return try {
            val exactAccount = record.username?.withExposed { it.contentEquals(account.toCharArray()) } == true
            if (!exactAccount || destination !in record.urls.mapNotNull(::gitDestination) || !current()) {
                null
            } else if (action == "get") {
                check(dao.version(id) == version)
                record.field("password")?.withExposed { password ->
                    buildJsonObject { put("username", account); put("password", password.concatToString()) }
                }
            } else {
                val replacement = if (action == "store") SensitiveText.from(arguments.argument("password")) else null
                try {
                    if (legacy != null) writer.save(legacy.copy(password = replacement), version) { current() }
                    else updateTyped(requireNotNull(item), replacement, current)
                } finally {
                    replacement?.clear()
                }
                JsonObject(emptyMap())
            }
        } finally {
            legacy?.clearSensitiveValues()
            item?.clearSensitiveValues()
        }
    }

    private suspend fun updateTyped(item: VaultItem, password: SensitiveText?, current: () -> Boolean) {
        val body = item.body as ItemPayload.Login
        check(current())
        items.update(item.copy(body = ItemPayload.Login(body.username, body.email, password, body.urls, body.otp)))
            .clearSensitiveValues()
    }
}

internal class DesktopOperationRecord(private val credential: Credential? = null, private val item: VaultItem? = null) {
    private val login = item?.body as? ItemPayload.Login
    val ssh = item?.body as? ItemPayload.SshKey
    val title get() = credential?.title ?: requireNotNull(item).title.withExposed(CharArray::concatToString)
    val username get() = login?.username ?: credential?.username
    val urls get() = login?.urls?.map { it.withExposed(CharArray::concatToString) } ?: credential?.urls.orEmpty()
        .map { it.value }
    val totp get() = login?.otp ?: credential?.totp
    val expiresSeconds get() = (item?.expiresAt?.div(1000) ?: credential?.expiresAt?.epochSeconds)
    val certificate get() = (item?.body as? ItemPayload.Certificate)?.chainPem?.withExposed(CharArray::concatToString)
    private val custom get() = item?.fields ?: credential?.customFields.orEmpty()

    val fieldNames: Set<String> get() =
        (listOf("username", "email", "password", "api_token") + custom.map { it.id.value })
            .filter { it.matches(Regex("[A-Za-z0-9_-]{1,128}")) && field(it) != null }.toSet()

    fun field(name: String): SensitiveText? = when (name) {
        "username" -> username
        "email" -> login?.email ?: credential?.email
        "password" -> login?.password ?: credential?.password ?: when (val body = item?.body) {
            is ItemPayload.DatabaseCredential -> body.password
            is ItemPayload.ServerCredential -> body.password
            is ItemPayload.WiFiCredential -> body.password
            else -> null
        }
        "api_token" -> (item?.body as? ItemPayload.ApiKey)?.key ?: credential?.apiKeys?.singleOrNull()
        else -> custom.singleOrNull { it.id.value == name }?.value
    }
}

internal fun gitDestination(url: String): GitDestination? = runCatching {
    val origin = requireNotNull(Target.origin(url))
    val uri = URI(url)
    require(uri.rawQuery == null && uri.rawFragment == null)
    val path = uri.rawPath.removePrefix("/").ifEmpty { null }
    require(path == null || path.length <= 2048 && path.split('/').all {
        it.matches(Regex("[A-Za-z0-9._~-]+")) && it !in setOf(".", "..")
    })
    val host = origin.removePrefix("https://")
    require(host.matches(Regex("[a-z0-9.-]+(?::[0-9]+)?")) && host.length <= 253)
    GitDestination(host, path)
}.getOrNull()
