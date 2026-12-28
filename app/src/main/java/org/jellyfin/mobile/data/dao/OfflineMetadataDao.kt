package org.jellyfin.mobile.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.jellyfin.mobile.data.entity.OfflineMetadataEntity
import java.util.UUID

@Dao
interface OfflineMetadataDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: OfflineMetadataEntity)

    @Query("SELECT * FROM offline_metadata WHERE item_id = :itemId LIMIT 1")
    suspend fun getByItemId(itemId: UUID): OfflineMetadataEntity?

    @Query("SELECT * FROM offline_metadata")
    suspend fun getAll(): List<OfflineMetadataEntity>

    @Query("DELETE FROM offline_metadata WHERE item_id = :itemId")
    suspend fun deleteByItemId(itemId: UUID)

    @Query("DELETE FROM offline_metadata")
    suspend fun clearAll()
}
