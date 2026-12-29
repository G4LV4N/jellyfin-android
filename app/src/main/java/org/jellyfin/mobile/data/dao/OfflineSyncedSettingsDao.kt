package org.jellyfin.mobile.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.jellyfin.mobile.data.entity.OfflineSyncedSettingsEntity

@Dao
interface OfflineSyncedSettingsDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: OfflineSyncedSettingsEntity)

    @Query("SELECT * FROM offline_synced_settings WHERE server_user_key = :serverUserKey LIMIT 1")
    suspend fun get(serverUserKey: String): OfflineSyncedSettingsEntity?

    @Query("SELECT * FROM offline_synced_settings WHERE pending_sync = 1")
    suspend fun getPendingSync(): List<OfflineSyncedSettingsEntity>

    @Query("SELECT * FROM offline_synced_settings ORDER BY updated_at_utc DESC LIMIT 1")
    suspend fun getLatest(): OfflineSyncedSettingsEntity?

    @Query("UPDATE offline_synced_settings SET pending_sync = 0 WHERE server_user_key = :serverUserKey AND updated_at_utc <= :syncedUpTo")
    suspend fun markSynced(serverUserKey: String, syncedUpTo: Long)
}
