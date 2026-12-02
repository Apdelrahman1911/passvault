package com.passvault.core.database.attachment

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.PaddedPayload
import com.passvault.core.database.entity.AttachmentRecordEntity
import com.passvault.core.database.repository.requireRecordIdentifier
import com.passvault.core.domain.repository.AttachmentInvalidFileNameException
import com.passvault.core.domain.repository.AttachmentPolicy
import kotlinx.coroutines.CancellationException

/** A filename read is isolated from sibling rows without losing the row's stable identity. */
internal sealed interface AttachmentFilenameRead {
    val collisionName: String

    data class Readable(
        val value: String,
        val requiresRename: Boolean,
    ) : AttachmentFilenameRead {
        override val collisionName: String = value
    }

    data class Corrupted(
        val attachmentId: String,
    ) : AttachmentFilenameRead {
        override val collisionName: String = "unreadable-attachment-$attachmentId"
    }
}

/**
 * Authenticates one filename while keeping corruption local to that row.
 *
 * Structural identity/state checks remain fail-closed. Only failures in the independently encrypted filename are
 * converted to [AttachmentFilenameRead.Corrupted], so callers can expose a repair/delete path for the stable row.
 */
internal suspend fun readAttachmentFilename(
    entity: AttachmentRecordEntity,
    expectedCredentialId: String,
    vek: ByteArray,
    cryptoEngine: CryptoEngine,
): AttachmentFilenameRead {
    entity.id.requireRecordIdentifier("Attachment ID")
    entity.credentialId.requireRecordIdentifier("Credential ID")
    require(entity.credentialId == expectedCredentialId)
    entity.keyDerivationContext.requireRecordIdentifier("Attachment key context")
    entity.requireStableStorageKind()

    var key: ByteArray? = null
    var plaintext: ByteArray? = null
    val associatedData = attachmentFilenameAssociatedData(entity.id, entity.credentialId)
    return try {
        key = cryptoEngine.deriveSubkey(vek, "attachment:${entity.keyDerivationContext}", KEY_BYTES).getOrThrow()
        plaintext = PaddedPayload.decrypt(
            cryptoEngine = cryptoEngine,
            storedCiphertext = entity.encryptedFilename,
            nonce = entity.filenameNonce,
            key = key,
            associatedData = associatedData,
            maxPlaintextBytes = MAX_FILENAME_UTF8_BYTES,
        ).getOrThrow()
        val fileName = AttachmentPolicy.validateStoredFileName(
            plaintext.decodeToString(throwOnInvalidSequence = true),
        )
        AttachmentFilenameRead.Readable(
            value = fileName,
            requiresRename = fileName.requiresCurrentPolicyRename(),
        )
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        AttachmentFilenameRead.Corrupted(entity.id)
    } finally {
        plaintext?.let(cryptoEngine::secureWipe)
        key?.let(cryptoEngine::secureWipe)
        cryptoEngine.secureWipe(associatedData)
    }
}

/**
 * Preserves the deployed v1 bytes while making their delimiter-free identifier invariant explicit.
 * A future identifier scheme that permits ':' requires a versioned, length-prefixed AAD format and migration.
 */
internal fun attachmentFilenameAssociatedData(attachmentId: String, credentialId: String): ByteArray {
    require(':' !in attachmentId && ':' !in credentialId) {
        "Attachment filename AAD identifiers must not contain its field delimiter"
    }
    return "passvault:attachment:$attachmentId:$credentialId:filename:v1".encodeToByteArray()
}

private fun String.requiresCurrentPolicyRename(): Boolean = try {
    AttachmentPolicy.validateFileName(this) != this
} catch (_: AttachmentInvalidFileNameException) {
    true
}

private const val KEY_BYTES = 32
private const val MAX_FILENAME_UTF8_BYTES = AttachmentPolicy.MAX_FILE_NAME_CODE_POINTS * 4
