package com.passvault.shared.di

import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.SessionId
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.shared.navigation.adapters.ExpansionBindings
import com.passvault.shared.navigation.adapters.PlatformExpansionProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.shared.expansion.buildLiveExpansionPanels
import com.passvault.shared.expansion.buildLiveSyncBindings
import com.passvault.shared.expansion.LiveSyncControls
import com.passvault.shared.expansion.monitorScheduledBackups

internal class DefaultExpansionProvider(
    private val vault: VaultRepository,
    private val createFile: suspend (ExpansionSession, String, FolderId?, Long?) -> CredentialId?,
    private val rotate: suspend (SensitiveText, SensitiveText) -> Unit,
    private val purgeTrash: suspend () -> Unit,
    private val catalogSession: ((SessionId) -> LiveCatalogSession)? = null,
    private val live: (suspend (ExpansionSession) -> LiveExpansionServices)? = null,
) : PlatformExpansionProvider {
    override fun observe(session: SessionId) = channelFlow {
        val guard = ExpansionSession(vault, session)
        guard.requireCurrent()
        val catalog = catalogSession?.invoke(session)
        val base = ExpansionBindings(
            catalog = catalog,
            compareVaultHealth = catalog?.let { it::compareVaultHealth },
            createEncryptedFile = { title, folder, expiry ->
                guard.requireCurrent()
                createFile(guard, title, folder, expiry)
            },
            rotateVaultKey = { current, replacement ->
                guard.requireCurrent()
                rotate(current, replacement)
            },
        )
        send(base)
        launch { purge(guard) }
        live?.invoke(guard)?.let { services ->
            val worker = launch {
                services.run { panels, sync ->
                    coroutineScope {
                        val bindings = base.copy(
                            panels = buildLiveExpansionPanels(panels),
                            syncControls = { LiveSyncControls(sync, panels.copySensitive) },
                        )
                        launch { monitorScheduledBackups(panels) }
                        val (devices, actions) = buildLiveSyncBindings(sync)
                        devices.collect { state -> send(bindings.copy(devices = state, deviceActions = actions)) }
                    }
                }
            }
            try {
                vault.getSessionState().first { it != VaultSessionState.Unlocked(session) }
            } finally {
                worker.cancelAndJoin()
            }
        }
    }

    private suspend fun purge(guard: ExpansionSession) {
        try {
            guard.requireCurrent()
            purgeTrash()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // The explicit Trash action can retry and report a failure.
        }
    }
}
