package com.passvault.core.database.repository

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.dao.PasskeyDao
import com.passvault.core.database.entity.PasskeyRecordEntity
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

/** Bind the database and lease to one slot. A worker-thread adapter can synchronously await transaction. */
class RoomPasskeyVaultBackend(private val database: VaultDatabase, private val session: VaultSessionManager) {
    suspend fun <T> transaction(block: suspend (ByteArray, RoomPasskeyRows) -> T): T =
        session.withUnlockedSession { key ->
            database.useWriterConnection { writer ->
                writer.immediateTransaction {
                    val rows = RoomPasskeyRows(database.passkeyDao(), coroutineContext)
                    try {
                        block(key, rows)
                    } finally {
                        rows.close()
                    }
                }
            }
        }
}

/** Row handles are confined to the admitting coroutine and expire when the transaction returns. */
class RoomPasskeyRows internal constructor(private val dao: PasskeyDao, private val owner: CoroutineContext) {
    private var active = true

    internal fun close() { active = false }

    private suspend fun checkAccess() {
        check(coroutineContext[Job] === owner[Job] && active)
        coroutineContext.ensureActive()
    }

    suspend fun all(): List<PasskeyRecordEntity> {
        checkAccess()
        return dao.all()
    }

    suspend fun find(id: ByteArray): PasskeyRecordEntity? {
        checkAccess()
        return dao.find(id)
    }

    suspend fun insert(row: PasskeyRecordEntity) {
        checkAccess()
        dao.insert(row)
    }

    suspend fun replace(row: PasskeyRecordEntity) {
        checkAccess()
        check(dao.replace(row) == 1)
    }
}
