package org.jellyfin.mobile.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Stores portable user preferences synced two-way between Online Mode and Offline Mode
 * (e.g. reader/player prefs, theme/accent, sort/view choices). Strictly excludes
 * device-local settings (download folder, Wi-Fi-only rule, cache size).
 */
@Entity(tableName = "offline_synced_settings")
data class OfflineSyncedSettingsEntity(
    @PrimaryKey
    @ColumnInfo(name = "server_user_key") val serverUserKey: String,

    @ColumnInfo(name = "server_id") val serverId: Long,
    @ColumnInfo(name = "user_id") val userId: Long,

    @ColumnInfo(name = "settings_json") val settingsJson: String = "{}",
    @ColumnInfo(name = "updated_at_utc") val updatedAtUtc: Long = 0L,
    @ColumnInfo(name = "pending_sync") val pendingSync: Boolean = false,
)
