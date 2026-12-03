package com.passvault.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey

@Entity(
    tableName = "item_state",
    primaryKeys = ["credential_id"],
    foreignKeys = [
        ForeignKey(
            entity = CredentialRecordEntity::class,
            parentColumns = ["id"],
            childColumns = ["credential_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
class ItemStateEntity(
    @ColumnInfo(name = "credential_id") val credentialId: String,
    @ColumnInfo(name = "revision_id") val revisionId: String,
    val nonce: ByteArray,
    val payload: ByteArray,
) {
    override fun toString(): String = "ItemStateEntity([REDACTED])"
}

@Entity(
    tableName = "item_history",
    primaryKeys = ["credential_id", "revision_id"],
    foreignKeys = [
        ForeignKey(
            entity = CredentialRecordEntity::class,
            parentColumns = ["id"],
            childColumns = ["credential_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
class ItemHistoryEntity(
    @ColumnInfo(name = "credential_id") val credentialId: String,
    @ColumnInfo(name = "revision_id") val revisionId: String,
    val nonce: ByteArray,
    val payload: ByteArray,
) {
    override fun toString(): String = "ItemHistoryEntity([REDACTED])"
}

@Entity(
    tableName = "item_templates",
    primaryKeys = ["id"],
)
class ItemTemplateEntity(
    val id: String,
    @ColumnInfo(name = "revision_id") val revisionId: String,
    val nonce: ByteArray,
    val payload: ByteArray,
) {
    override fun toString(): String = "ItemTemplateEntity([REDACTED])"
}
