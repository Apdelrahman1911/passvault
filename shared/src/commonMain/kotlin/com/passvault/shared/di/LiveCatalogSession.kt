package com.passvault.shared.di

import com.passvault.core.database.multivault.VaultCatalogRepository
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.SessionId
import com.passvault.shared.navigation.adapters.CatalogSession

/** A capability for one unlocked session of one Room graph. */
internal class LiveCatalogSession(
    private val slots: VaultSlotManager,
    private val slot: ActiveVaultSlot,
    private val session: SessionId,
) : CatalogSession {
    override suspend fun access(operation: suspend (VaultCatalogRepository) -> Unit) =
        slots.access(slot, session, operation)

    override suspend fun transition(operation: suspend (VaultCatalogRepository) -> Unit) =
        slots.transition(slot, session, operation)

    override suspend fun delete(id: String, password: SensitiveText) =
        slots.deleteVault(slot, session, id, password)

    suspend fun recordHealth(score: Int, count: Int) = slots.recordHealth(slot, session, score, count)

    suspend fun compareVaultHealth() = slots.compareHealth(slot, session)
}
