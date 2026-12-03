package com.passvault.core.database.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "passkey_records")
class PasskeyRecordEntity(
    @PrimaryKey val id: ByteArray,
    val nonce: ByteArray,
    val ciphertext: ByteArray,
) {
    override fun toString() = "PasskeyRecordEntity([REDACTED])"
}
