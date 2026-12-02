package com.passvault.core.domain.item

import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CustomField
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.TagId

data class VaultItem(
    val id: CredentialId,
    val revision: String,
    val title: SensitiveText,
    val body: ItemPayload,
    val notes: SensitiveText? = null,
    val fields: List<CustomField> = emptyList(),
    val folder: FolderId? = null,
    val tags: Set<TagId> = emptySet(),
    val attachments: List<AttachmentId> = emptyList(),
    val favorite: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
    val lastUsedAt: Long? = null,
    val expiresAt: Long? = null,
    val deletedAt: Long? = null,
    val trashPurgeAt: Long? = null,
) {
    fun clearSensitiveValues() {
        title.clear()
        body.clear()
        notes?.clear()
        fields.forEach { it.value.clear() }
    }

    override fun toString(): String = "VaultItem([REDACTED])"
}
