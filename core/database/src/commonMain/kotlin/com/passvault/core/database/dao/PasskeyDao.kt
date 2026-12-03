package com.passvault.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.passvault.core.database.entity.PasskeyRecordEntity

@Dao
interface PasskeyDao {
    @Query("SELECT * FROM passkey_records ORDER BY id")
    suspend fun all(): List<PasskeyRecordEntity>

    @Query("SELECT * FROM passkey_records WHERE id = :id")
    suspend fun find(id: ByteArray): PasskeyRecordEntity?

    @Insert
    suspend fun insert(row: PasskeyRecordEntity)

    @Update
    suspend fun replace(row: PasskeyRecordEntity): Int
}
