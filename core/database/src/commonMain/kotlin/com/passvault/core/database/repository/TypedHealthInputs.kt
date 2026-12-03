package com.passvault.core.database.repository

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.database.dao.CredentialDao
import com.passvault.core.database.item.ItemEnvelopeCipher
import com.passvault.core.database.item.ItemPurpose
import com.passvault.core.database.item.ItemStateCodec
import com.passvault.core.database.item.UnsupportedItemFormatException
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.UrlValue
import com.passvault.core.domain.repository.CredentialHealthInput
import kotlin.time.Instant

internal fun isInsecureHttp(url: String): Boolean =
    url.startsWith("http://", ignoreCase = true) && UrlValue(url).host() != null

/** Isolate the authority before discarding user info. Validate the host with the domain URL policy. */
internal fun healthUrlHost(url: String): String? {
    val schemeEnd = url.indexOf("://")
    if (schemeEnd <= 0 || url.any(::invalidHealthUrlChar)) return null
    val authorityStart = schemeEnd + 3
    val authorityEnd = url.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
    val authority = url.substring(authorityStart, if (authorityEnd < 0) url.length else authorityEnd)
    return healthAuthorityHost(url.substring(0, authorityStart), authority)
}

private fun invalidHealthUrlChar(char: Char): Boolean =
    char == '\\' || char.isWhitespace() || char.isISOControl()

private fun healthAuthorityHost(schemePrefix: String, authority: String): String? {
    if (authority.count { it == '@' } > 1) return null
    val address = authority.substringAfterLast('@')
    val host = UrlValue(schemePrefix + address).host()
    // UrlValue.host() strips one www prefix for display. Classification uses the full host.
    return host?.let { if (address.startsWith("www.", ignoreCase = true)) "www.$it" else it }
}

internal suspend fun appendTypedHealth(
    dao: CredentialDao, crypto: CryptoEngine, key: ByteArray, inputs: MutableList<CredentialHealthInput>,
    isSensitiveAccount: (CredentialId, Set<String>) -> Boolean,
) {
    val cipher = ItemEnvelopeCipher(crypto)
    var after = ""
    var vaultId: String? = null
    while (true) {
        val page = dao.typedHealthPage(after, 8)
        if (page.isEmpty()) return
        val vault = vaultId ?: dao.healthVaultId().also { vaultId = it }
        for (row in page) {
            val bytes = cipher.decrypt(
                key, vault, ItemPurpose.STATE, row.credentialId, row.revisionId, row.nonce, row.payload,
            )
            val item = try {
                ItemStateCodec.decode(bytes, row.credentialId, row.revisionId)
            } catch (_: UnsupportedItemFormatException) {
                continue
            } finally {
                bytes.fill(0)
            }
            try {
                if (item.deletedAt == null && (item.body is ItemPayload.Login || item.expiresAt != null)) {
                    val urls = (item.body as? ItemPayload.Login)?.urls.orEmpty()
                    val hosts = urls.mapNotNullTo(mutableSetOf()) { healthUrlHost(it.toStringUnsafe()) }
                    inputs += item.healthInput(isSensitiveAccount(item.id, hosts))
                }
            } finally {
                item.clearSensitiveValues()
            }
        }
        after = page.last().credentialId
    }
}

private fun VaultItem.healthInput(sensitive: Boolean): CredentialHealthInput {
    val login = body as? ItemPayload.Login
    fun copy(value: SensitiveText?) = value?.withExposed { SensitiveText.from(it) }
    return CredentialHealthInput(
        id = id, type = if (login != null) CredentialType.Login else CredentialType.Custom(body.type.name),
        title = title.toStringUnsafe(), username = copy(login?.username), email = copy(login?.email),
        password = copy(login?.password), isFavorite = favorite, folderId = folder, tagIds = tags,
        createdAt = Instant.fromEpochMilliseconds(createdAt), updatedAt = Instant.fromEpochMilliseconds(updatedAt),
        lastUsedAt = lastUsedAt?.let(Instant::fromEpochMilliseconds), passwordHealth = PasswordHealth.UNKNOWN,
        passwordChangedAt = null, expiresAt = expiresAt?.let(Instant::fromEpochMilliseconds),
        insecureHttp = login?.urls?.any { isInsecureHttp(it.toStringUnsafe()) },
        hasStoredTotp = login?.let { it.otp != null },
        sensitiveAccountWithoutTwoFactor = login?.let { sensitive && it.otp == null },
    )
}
