package com.passvault.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.passvault.core.database.entity.PasswordHistoryRecordEntity

/**
 * Minimal encrypted password-history access used by the credential repository.
 * History insertion during credential edits is part of CredentialDao's single
 * transaction. Health scans read only the latest timestamp for legacy rows.
 */
@Dao
interface PasswordHistoryDao {
    @Query("DELETE FROM password_history_records WHERE credential_id = :credentialId")
    suspend fun clear(credentialId: String)

    @Query(
        "SELECT credential_id AS credentialId, MAX(changed_at) AS changedAt FROM password_history_records " +
            "WHERE credential_id IN (:ids) GROUP BY credential_id",
    )
    suspend fun latestChanges(ids: List<String>): List<LatestPasswordChange>

    @Update
    suspend fun update(entity: PasswordHistoryRecordEntity): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: PasswordHistoryRecordEntity): Long

    @Query(
        "SELECT * FROM password_history_records " +
            "WHERE credential_id = :credentialId ORDER BY changed_at DESC, id DESC",
    )
    suspend fun getByCredential(credentialId: String): List<PasswordHistoryRecordEntity>

    @Query("""
        SELECT * FROM password_history_records
        WHERE credential_id = :credentialId
        ORDER BY changed_at DESC, id DESC
        LIMIT 1
    """)
    suspend fun getLatestByCredential(credentialId: String): PasswordHistoryRecordEntity?
}

data class LatestPasswordChange(val credentialId: String, val changedAt: Long)
