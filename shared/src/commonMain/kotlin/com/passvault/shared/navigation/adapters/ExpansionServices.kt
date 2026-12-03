package com.passvault.shared.navigation.adapters

import com.passvault.core.domain.model.VaultSessionState
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart

internal class ExpansionServices(
    private val platform: PlatformExpansionProvider?,
    private val fallback: PlatformExpansionProvider,
) {
    fun observe(session: VaultSessionState) = when (session) {
        is VaultSessionState.Unlocked -> {
            val shared = fallback.observe(session.sessionId)
            val external = platform?.observe(session.sessionId)
                ?.onStart { emit(ExpansionBindings()) }
                ?.catch { emit(ExpansionBindings()) }
                ?: flowOf(ExpansionBindings())
            combine(shared, external) { defaults, externalBindings -> externalBindings.withSharedFallback(defaults) }
                .catch { emit(ExpansionBindings()) }
        }
        else -> flowOf(ExpansionBindings())
    }
}
