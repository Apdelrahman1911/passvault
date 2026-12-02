package com.passvault.core.database.backup

/** Lightweight result retained after streamed row validation. */
internal data class ValidatedBackupStream(
    val manifest: BackupStreamManifest,
    val managedAttachmentIds: List<String>,
    val passkeys: PasskeyBackupCounts = PasskeyBackupCounts(),
)

/** Stateful referential validator that never retains encrypted row payloads. */
internal interface BackupStreamValidator {
    val manifest: BackupStreamManifest

    val typedAnchorIds: Set<String>

    fun accept(value: BackupMetadataValue)

    fun finish(): ValidatedBackupStream
}
