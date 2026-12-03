package com.passvault.shared.di

import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.AttachmentMetadata
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.AttachmentContentSource
import com.passvault.core.domain.repository.AttachmentRepository
import com.passvault.feature.credential.AttachmentFileSelectionCancelled
import com.passvault.feature.credential.AttachmentFileStore
import com.passvault.feature.credential.AttachmentOutputAction
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal class TypedAttachmentFiles(
    private val items: VaultItemRepository,
    private val attachments: AttachmentRepository,
    private val files: AttachmentFileStore,
    private val session: ExpansionSession,
) {
    @Suppress("TooGenericExceptionCaught") // Compensate a partially created item before propagating any failure.
    suspend fun create(title: String, folder: FolderId?, expiresAt: Long?): CredentialId? {
        val source = select() ?: return null
        val draft = VaultItem(
            CredentialId(""), "", SensitiveText.from(title), ItemPayload.EncryptedFile(emptyList()),
            folder = folder, expiresAt = expiresAt, createdAt = 0, updatedAt = 0,
        )
        var created: VaultItem? = null
        var handedOff = false
        return try {
            session.requireCurrent()
            created = items.create(draft)
            handedOff = true
            attach(created.id, source)
            created.id
        } catch (failure: Exception) {
            created?.let { candidate ->
                withContext(NonCancellable) { runCatching { discard(candidate.id) } }
            }
            throw failure
        } finally {
            draft.clearSensitiveValues()
            created?.clearSensitiveValues()
            if (!handedOff) close(source)
        }
    }

    suspend fun list(id: CredentialId): List<AttachmentMetadata> =
        items.listAttachments(id, session::requireCurrent)

    private suspend fun select(): AttachmentContentSource? {
        session.requireCurrent()
        val selected = files.selectForImport()
        if (selected.exceptionOrNull() is AttachmentFileSelectionCancelled) return null
        return selected.getOrThrow()
    }

    suspend fun add(id: CredentialId): Boolean {
        val source = select() ?: return false
        attach(id, source)
        return true
    }

    @Suppress("TooGenericExceptionCaught") // Close picker content or compensate any failed reference update.
    private suspend fun attach(id: CredentialId, source: AttachmentContentSource) {
        try {
            session.requireCurrent()
        } catch (failure: Exception) {
            close(source)
            throw failure
        }
        val attachment = attachments.import(id, source).getOrThrow()
        try {
            refreshFileReferences(id, attachment.id, add = true)
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                runCatching {
                    session.requireCurrent()
                    attachments.delete(id, attachment.id).getOrThrow()
                }
            }
            throw failure
        }
    }

    private suspend fun close(source: AttachmentContentSource) = withContext(NonCancellable) {
        runCatching { source.close() }
        Unit
    }

    suspend fun delete(id: CredentialId, attachment: AttachmentId) {
        session.requireCurrent()
        refreshFileReferences(id, attachment, add = false)
        attachments.delete(id, attachment).getOrThrow()
    }

    suspend fun rename(id: CredentialId, attachment: AttachmentId, name: String) {
        session.requireCurrent()
        attachments.rename(id, attachment, name).getOrThrow()
    }

    suspend fun open(id: CredentialId, attachment: AttachmentMetadata, action: AttachmentOutputAction) {
        session.requireCurrent()
        val output = files.createOutput(attachment, action).getOrThrow()
        try {
            session.requireCurrent()
            attachments.copyContentTo(id, attachment.id, output.sink).getOrThrow()
            session.requireCurrent()
            output.present().getOrThrow()
        } finally {
            withContext(NonCancellable) { output.abort() }
        }
    }

    private suspend fun refreshFileReferences(id: CredentialId, attachment: AttachmentId, add: Boolean) {
        session.requireCurrent()
        val current = requireNotNull(items.get(id))
        try {
            val file = current.body as? ItemPayload.EncryptedFile ?: return
            val references = if (add) (file.files + attachment).distinct() else file.files - attachment
            items.update(current.copy(body = ItemPayload.EncryptedFile(references))).clearSensitiveValues()
        } finally {
            current.clearSensitiveValues()
        }
    }

    private suspend fun discard(id: CredentialId) {
        session.requireCurrent()
        val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
        items.moveToTrash(id, now + 60_000).clearSensitiveValues()
        items.permanentlyDelete(id)
    }
}
