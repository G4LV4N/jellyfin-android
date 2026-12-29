package org.jellyfin.mobile.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Cached snapshot of the user's online My Media library views (exact names, IDs, order,
 * and hidden flags) and Emby-style Home Screen layout sections for Offline Mode.
 */
@Entity(tableName = "offline_home_snapshot")
data class OfflineHomeSnapshotEntity(
    @PrimaryKey
    @ColumnInfo(name = "server_user_key") val serverUserKey: String,

    @ColumnInfo(name = "server_id") val serverId: Long,
    @ColumnInfo(name = "user_id") val userId: Long,

    @ColumnInfo(name = "views_json") val viewsJson: String = "[]",
    @ColumnInfo(name = "sections_json") val sectionsJson: String = "[]",
    @ColumnInfo(name = "updated_at") val updatedAt: Long = System.currentTimeMillis(),
)
