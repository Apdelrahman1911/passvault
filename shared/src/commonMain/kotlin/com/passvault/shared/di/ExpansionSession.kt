package com.passvault.shared.di

import com.passvault.core.domain.model.SessionId
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.VaultRepository
import kotlinx.coroutines.flow.first

internal class ExpansionSession(private val vault: VaultRepository, private val expected: SessionId?) {
    suspend fun requireCurrent() {
        check(expected != null && vault.unlockedSessionId() == expected) { "Vault session unavailable" }
    }
}

internal suspend fun VaultRepository.unlockedSessionId() =
    (getSessionState().first() as? VaultSessionState.Unlocked)?.sessionId
