package org.jellyfin.mobile.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.jellyfin.mobile.data.entity.OfflineHomeSnapshotEntity

@Dao
interface OfflineHomeSnapshotDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: OfflineHomeSnapshotEntity)

    @Query("SELECT * FROM offline_home_snapshot WHERE server_user_key = :serverUserKey LIMIT 1")
    suspend fun get(serverUserKey: String): OfflineHomeSnapshotEntity?

    @Query("SELECT * FROM offline_home_snapshot ORDER BY updated_at DESC LIMIT 1")
    suspend fun getLatest(): OfflineHomeSnapshotEntity?
}
