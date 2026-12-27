package org.jellyfin.mobile.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import org.jellyfin.mobile.data.entity.OfflineReadingProgressEntity
import java.util.UUID

@Dao
interface OfflineReadingProgressDao {
    @Query("SELECT * FROM offline_reading_progress")
    fun observeAll(): Flow<List<OfflineReadingProgressEntity>>

    @Query("SELECT * FROM offline_reading_progress WHERE item_id = :itemId")
    suspend fun getByItemId(itemId: UUID): OfflineReadingProgressEntity?

    @Query("SELECT * FROM offline_reading_progress WHERE pending_sync = 1 ORDER BY updated_at ASC")
    suspend fun getPendingSync(): List<OfflineReadingProgressEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: OfflineReadingProgressEntity)

    @Query("UPDATE offline_reading_progress SET pending_sync = 0 WHERE item_id = :itemId AND updated_at <= :syncedUpTo")
    suspend fun markSynced(itemId: UUID, syncedUpTo: Long)

    @Query("DELETE FROM offline_reading_progress WHERE item_id = :itemId")
    suspend fun deleteByItemId(itemId: UUID)

    @Query("DELETE FROM offline_reading_progress")
    suspend fun deleteAll()
}
