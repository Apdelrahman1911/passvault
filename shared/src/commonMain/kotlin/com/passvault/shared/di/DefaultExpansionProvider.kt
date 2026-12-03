package com.passvault.shared.di

import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.SessionId
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.shared.navigation.adapters.ExpansionBindings
import com.passvault.shared.navigation.adapters.PlatformExpansionProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow

internal class DefaultExpansionProvider(
    private val vault: VaultRepository,
    private val createFile: suspend (ExpansionSession, String, FolderId?, Long?) -> CredentialId?,
    private val rotate: suspend (SensitiveText, SensitiveText) -> Unit,
    private val purgeTrash: suspend () -> Unit,
    private val catalogSession: ((SessionId) -> LiveCatalogSession)? = null,
) : PlatformExpansionProvider {
    override fun observe(session: SessionId) = flow {
        val guard = ExpansionSession(vault, session)
        guard.requireCurrent()
        val catalog = catalogSession?.invoke(session)
        emit(ExpansionBindings(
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
        ))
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
