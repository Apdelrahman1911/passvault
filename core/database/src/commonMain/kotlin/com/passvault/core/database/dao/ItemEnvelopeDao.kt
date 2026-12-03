package com.passvault.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.passvault.core.database.entity.ItemHistoryEntity
import com.passvault.core.database.entity.ItemStateEntity
import com.passvault.core.database.entity.ItemTemplateEntity

@Dao
@Suppress("TooManyFunctions") // State, revision retention, and restore share one transaction boundary.
interface ItemEnvelopeDao {
    @Query("SELECT * FROM item_state WHERE credential_id = :id")
    suspend fun state(id: String): ItemStateEntity?

    @Query("SELECT * FROM item_history WHERE credential_id = :id AND revision_id = :revision")
    suspend fun revision(id: String, revision: String): ItemHistoryEntity?

    @Query("SELECT revision_id FROM item_history WHERE credential_id = :id ORDER BY rowid DESC")
    suspend fun revisions(id: String): List<String>

    @Query("DELETE FROM item_history WHERE credential_id = :id")
    suspend fun clearRevisions(id: String)

    @Query(
        "DELETE FROM item_history WHERE credential_id = :id AND rowid NOT IN " +
            "(SELECT rowid FROM item_history WHERE credential_id = :id ORDER BY rowid DESC LIMIT :keep)",
    )
    suspend fun trimRevisions(id: String, keep: Int)

    @Update
    suspend fun update(state: ItemStateEntity): Int

    @Update
    suspend fun update(history: ItemHistoryEntity): Int

    @Update
    suspend fun update(template: ItemTemplateEntity): Int

    @Query("SELECT * FROM item_templates WHERE id = :id")
    suspend fun template(id: String): ItemTemplateEntity?

    @Query("SELECT COUNT(*) FROM item_state")
    suspend fun stateCount(): Int

    @Query("SELECT COUNT(*) FROM item_history")
    suspend fun historyCount(): Int

    @Query("SELECT COUNT(*) FROM item_templates")
    suspend fun templateCount(): Int

    @Query("SELECT * FROM item_state WHERE credential_id IN (:ids)")
    suspend fun statesById(ids: List<String>): List<ItemStateEntity>

    @Query("SELECT * FROM item_state WHERE credential_id > :after ORDER BY credential_id LIMIT :limit")
    suspend fun states(after: String, limit: Int): List<ItemStateEntity>

    @Query("SELECT rowid AS sequence, * FROM item_history WHERE rowid > :after ORDER BY rowid LIMIT 1")
    suspend fun nextHistory(after: Long): OrderedHistoryRow?

    @Query("SELECT * FROM item_templates WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun templates(after: String, limit: Int): List<ItemTemplateEntity>

    @Insert
    suspend fun insert(state: ItemStateEntity)

    @Insert
    suspend fun insert(history: ItemHistoryEntity)

    @Insert
    suspend fun insert(template: ItemTemplateEntity)
}

class OrderedHistoryRow(
    val sequence: Long,
    @androidx.room.Embedded val value: ItemHistoryEntity,
)
