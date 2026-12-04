package com.passvault.provider

import com.passvault.core.domain.model.Credential
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.UrlValue
import com.passvault.core.domain.model.CustomField
import com.passvault.core.domain.model.CustomFieldId
import java.net.URI
import java.util.UUID

internal data class Target(val value: String, val native: Boolean) {
    override fun toString() = "Target([REDACTED])"

    fun matches(record: Credential): Boolean = if (native) {
        record.customFields.any { field ->
            field.name == NATIVE_BINDING && field.value.withExposed { it.contentEquals(value.toCharArray()) }
        }
    } else record.urls.any { origin(it.value) == value }

    fun bindings() = if (native) listOf(
        CustomField(CustomFieldId(UUID.randomUUID().toString()), NATIVE_BINDING, SensitiveText.from(value), true),
    ) else emptyList()

    fun urls() = if (native) emptyList() else listOf(UrlValue(value))

    companion object {
        private const val NATIVE_BINDING = "PassVault Android target v1"

        fun origin(value: String): String? = runCatching {
            val uri = URI(value)
            require(uri.scheme.equals("https", true) && uri.rawUserInfo == null)
            val host = requireNotNull(uri.host).lowercase()
            require(!host.endsWith('.') && !uri.rawAuthority.endsWith(':'))
            val port = uri.port
            require(port == -1 || port in 1..65535)
            "https://$host" + if (port in setOf(-1, 443)) "" else ":$port"
        }.getOrNull()
    }
}

internal data class ProviderContext(
    val target: Target, val client: String, val document: String, val generation: String,
    val vault: String = "",
    val selectionDocument: String = document,
) {
    override fun toString() = "ProviderContext([REDACTED])"
}

internal data class Candidate(
    val handle: String, val title: String, val maskedUser: String, val favorite: Boolean,
    val selectionId: String = handle,
) {
    override fun toString() = "Candidate([REDACTED])"
}
internal data class CandidateQuery(
    val search: String = "", val after: String? = null, val limit: Int = 20, val favoritesOnly: Boolean = false,
)

internal class CandidatePage(val items: List<Candidate>, val next: String?)
internal enum class RequestedField { USERNAME, EMAIL, PASSWORD, OTP }
internal class Resolved(
    val values: Map<RequestedField, CharArray>, val expiresAt: Long?, val updateHandle: String? = null,
) : AutoCloseable {
    override fun close() = values.values.forEach { it.fill('\u0000') }
}

internal interface ProviderPort {
    suspend fun session(): String?
    suspend fun vaultId(): String
    suspend fun vaultName(): String = "PassVault"
    suspend fun candidates(context: ProviderContext, fields: Set<RequestedField>): List<Candidate>
    suspend fun page(context: ProviderContext, fields: Set<RequestedField>, query: CandidateQuery): CandidatePage
    suspend fun resolve(context: ProviderContext, handle: String, fields: Set<RequestedField>): Resolved
    suspend fun propose(context: ProviderContext, username: CharArray, password: CharArray, selected: String?): String?
    suspend fun commit(context: ProviderContext, handle: String)
    fun revoke(client: String? = null)
}
