package com.passvault.core.domain.provider

import kotlinx.coroutines.flow.MutableStateFlow

sealed interface ProviderTarget {
    data class Web(val canonicalOrigin: String) : ProviderTarget
    data class Android(val packageName: String, val signerHashes: Set<String>) : ProviderTarget
}

class ProviderHandle(val token: String) {
    override fun toString() = "ProviderHandle([redacted])"
}

enum class ProviderField { USERNAME, EMAIL, PASSWORD, OTP }

class ProviderFieldMask(val fields: Set<ProviderField>)

class ProviderSession(val vaultId: String, val client: String, val request: String, val generation: Long)
class ProviderCandidate(val label: String, val favorite: Boolean, val handle: ProviderHandle)
class ProviderSavePreview(val handle: ProviderHandle, val updatesExisting: Boolean)

/** Implementations bind single-use handles to target, operation, session and field mask for at most 30 seconds. */
interface ProviderService {
    /** Return at most 20 matches from the selected unlocked vault. */
    suspend fun candidates(
        target: ProviderTarget,
        session: ProviderSession,
        mask: ProviderFieldMask,
        prefix: String?,
    ): List<ProviderCandidate>

    suspend fun resolve(
        handle: ProviderHandle,
        target: ProviderTarget,
        session: ProviderSession,
        mask: ProviderFieldMask,
    ): ProviderValues

    suspend fun proposeSave(
        target: ProviderTarget,
        session: ProviderSession,
        values: ProviderValues,
        expectedEntryRevision: Long?,
    ): ProviderSavePreview

    /** Atomically recheck generation and revision. Repeating an approved operation ID returns its original outcome. */
    suspend fun commitSave(
        handle: ProviderHandle,
        session: ProviderSession,
        target: ProviderTarget,
        operationId: String,
    )
    fun revoke()
}

class ProviderValues(val fields: Map<ProviderField, CharArray>) {
    fun clear() = fields.values.forEach { it.fill('\u0000') }
    override fun toString() = "ProviderValues([redacted])"
}

class RevocationGenerationTracker {
    private val state = MutableStateFlow(0L)
    val generation: Long get() = state.value

    fun revoke() {
        do {
            val previous = generation
            check(previous < Long.MAX_VALUE)
        } while (!state.compareAndSet(previous, previous + 1))
    }

    fun requireCurrent(expected: Long) = check(generation == expected) { "Provider operation revoked" }
}
