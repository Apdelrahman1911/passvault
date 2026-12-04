package com.passvault.desktop.provider

import com.passvault.provider.Candidate
import com.passvault.provider.CandidatePage
import com.passvault.provider.CandidateQuery
import com.passvault.provider.ProviderContext
import com.passvault.provider.ProviderPort
import com.passvault.provider.RequestedField
import com.passvault.provider.Resolved
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class DesktopBrokerSessionsTest {
    @Test
    fun `vault selection is confined to the admitted vaults and their original sessions`() = runTest {
        val primary = FixturePort("primary")
        val secondary = FixturePort("secondary")
        val sessions = DesktopBrokerSessions(primary) { listOf(secondary) }
        assertNotNull(sessions.open()).use { binding ->
            assertEquals(listOf("primary", "secondary"), binding.available().map { it.id })
            assertEquals(primary, binding.select("").port)
            assertEquals(secondary, binding.select("secondary").port)
            assertFailsWith<IllegalArgumentException> { binding.select("not-enrolled") }
            secondary.generation = "replacement"
            assertEquals(listOf("primary"), binding.available().map { it.id })
            assertFailsWith<IllegalArgumentException> { binding.select("secondary") }
        }
        assertEquals(1, primary.revocations)
        assertEquals(1, secondary.revocations)
    }

    private class FixturePort(private val id: String) : ProviderPort {
        var generation = "unlocked"
        var revocations = 0

        override suspend fun session() = generation
        override suspend fun vaultId() = id
        override suspend fun candidates(context: ProviderContext, fields: Set<RequestedField>) = emptyList<Candidate>()
        override suspend fun page(context: ProviderContext, fields: Set<RequestedField>, query: CandidateQuery) =
            CandidatePage(emptyList(), null)

        override suspend fun resolve(
            context: ProviderContext, handle: String, fields: Set<RequestedField>,
        ): Resolved = error("No fixture values")

        override suspend fun propose(
            context: ProviderContext, username: CharArray, password: CharArray, selected: String?,
        ): String? = null

        override suspend fun commit(context: ProviderContext, handle: String) = Unit

        override fun revoke(client: String?) { revocations++ }
    }
}
