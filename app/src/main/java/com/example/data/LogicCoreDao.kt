package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface LogicCoreDao {
    @Query("SELECT * FROM knowledge_items ORDER BY id DESC LIMIT :limit")
    fun observeRecentItems(limit: Int = 100): Flow<List<KnowledgeItemEntity>>

    @Query("SELECT content FROM knowledge_items ORDER BY id ASC")
    suspend fun getAllItemContents(): List<String>

    @Query("SELECT COUNT(*) FROM knowledge_items")
    fun observeItemCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItem(item: KnowledgeItemEntity): Long

    @Query("DELETE FROM knowledge_items WHERE id = :id")
    suspend fun deleteItemById(id: Long)

    @Query("DELETE FROM knowledge_items")
    suspend fun clearItems()

    @Query("SELECT * FROM sat_runs ORDER BY id DESC LIMIT :limit")
    fun observeRecentRuns(limit: Int = 100): Flow<List<SatRunEntity>>

    @Query("SELECT COUNT(*) FROM sat_runs")
    fun observeRunCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSatRun(run: SatRunEntity): Long

    @Query("DELETE FROM sat_runs WHERE id = :id")
    suspend fun deleteSatRunById(id: Long)

    @Query("DELETE FROM sat_runs")
    suspend fun clearSatRuns()
}
