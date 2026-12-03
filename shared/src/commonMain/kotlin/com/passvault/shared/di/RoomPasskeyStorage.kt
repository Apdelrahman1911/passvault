package com.passvault.shared.di

import com.passvault.core.database.entity.PasskeyRecordEntity
import com.passvault.core.database.repository.RoomPasskeyRows
import com.passvault.core.database.repository.RoomPasskeyVaultBackend
import com.passvault.core.passkeys.EncryptedPasskeyRow
import com.passvault.core.passkeys.PasskeyVaultRows
import com.passvault.core.passkeys.PasskeyVaultStorage
import kotlinx.coroutines.runBlocking

/** Provider operations are synchronous worker-thread entry points. Keep row calls in Room's coroutine. */
internal class RoomPasskeyStorage(
    private val backend: Lazy<RoomPasskeyVaultBackend>,
    private val session: ExpansionSession,
) : PasskeyVaultStorage {
    override fun <T> transaction(block: suspend (ByteArray, PasskeyVaultRows) -> T): T = runBlocking {
        session.requireCurrent()
        backend.value.transaction { key, rows ->
            session.requireCurrent()
            block(key, EncryptedRows(rows))
        }
    }
}

private class EncryptedRows(private val rows: RoomPasskeyRows) : PasskeyVaultRows {
    override suspend fun all() = rows.all().map(::encrypted)
    override suspend fun find(id: ByteArray) = rows.find(id)?.let(::encrypted)
    override suspend fun insert(row: EncryptedPasskeyRow) = rows.insert(entity(row))
    override suspend fun replace(row: EncryptedPasskeyRow) = rows.replace(entity(row))

    private fun encrypted(row: PasskeyRecordEntity) = EncryptedPasskeyRow(row.id, row.nonce, row.ciphertext)
    private fun entity(row: EncryptedPasskeyRow) = PasskeyRecordEntity(row.id, row.nonce, row.ciphertext)
}
