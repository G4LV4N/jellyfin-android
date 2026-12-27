package org.jellyfin.mobile.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

/**
 * Tracks offline reading progress for downloaded books, PDFs, and comics/manga so progress
 * persists across app restarts and syncs back to Jellyfin when online.
 */
@Entity(
    tableName = "offline_reading_progress",
    indices = [
        Index(value = ["pending_sync"]),
        Index(value = ["server_id", "user_id"]),
    ],
)
data class OfflineReadingProgressEntity(
    @PrimaryKey
    @ColumnInfo(name = "item_id") val itemId: UUID,

    @ColumnInfo(name = "server_id") val serverId: Long,
    @ColumnInfo(name = "user_id") val userId: Long,

    @ColumnInfo(name = "page_index") val pageIndex: Int = 0,
    @ColumnInfo(name = "page_count") val pageCount: Int = 0,
    @ColumnInfo(name = "epub_cfi") val epubCfi: String? = null,
    @ColumnInfo(name = "is_completed") val isCompleted: Boolean = false,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "pending_sync") val pendingSync: Boolean = true,
)
