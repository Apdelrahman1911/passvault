package com.passvault.android.credentials

import com.passvault.provider.CandidateQuery
import com.passvault.provider.ProviderContext
import com.passvault.provider.ProviderPort
import com.passvault.provider.RequestedField

/** Android services outlive the Compose vault graph. Resolve a fresh port at each request boundary. */
internal class SelectedProviderPort(private val selected: () -> ProviderPort?) : ProviderPort {
    private fun current() = checkNotNull(selected()) { "Vault slot unavailable" }

    override suspend fun session() = selected()?.session()
    override suspend fun vaultId() = current().vaultId()
    override suspend fun vaultName() = current().vaultName()

    override suspend fun candidates(context: ProviderContext, fields: Set<RequestedField>) =
        current().candidates(context, fields)

    override suspend fun page(context: ProviderContext, fields: Set<RequestedField>, query: CandidateQuery) =
        current().page(context, fields, query)

    override suspend fun resolve(context: ProviderContext, handle: String, fields: Set<RequestedField>) =
        current().resolve(context, handle, fields)

    override suspend fun propose(
        context: ProviderContext,
        username: CharArray,
        password: CharArray,
        selected: String?,
    ) = current().propose(context, username, password, selected)

    override suspend fun commit(context: ProviderContext, handle: String) = current().commit(context, handle)

    override fun revoke(client: String?) {
        selected()?.revoke(client)
    }
}
