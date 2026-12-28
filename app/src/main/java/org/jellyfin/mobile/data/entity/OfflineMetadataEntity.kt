package org.jellyfin.mobile.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import java.util.UUID

/**
 * Lightweight organization metadata captured when an item is queued for offline download.
 * Stored in a dedicated table added via non-destructive MIGRATION_6_7 so existing
 * download rows and queued reading progress survive upgrades untouched.
 */
@Entity(tableName = "offline_metadata")
data class OfflineMetadataEntity(
    @PrimaryKey
    @ColumnInfo(name = "item_id") val itemId: UUID,

    @ColumnInfo(name = "library_category") val libraryCategory: String,
    @ColumnInfo(name = "item_type") val itemType: String,

    @ColumnInfo(name = "parent_series_id") val parentSeriesId: String? = null,
    @ColumnInfo(name = "parent_series_name") val parentSeriesName: String? = null,

    @ColumnInfo(name = "season_name") val seasonName: String? = null,
    @ColumnInfo(name = "season_number") val seasonNumber: Int? = null,
    @ColumnInfo(name = "episode_number") val episodeNumber: Int? = null,

    @ColumnInfo(name = "album_name") val albumName: String? = null,
    @ColumnInfo(name = "album_artist") val albumArtist: String? = null,

    @ColumnInfo(name = "sort_order") val sortOrder: Double? = null,

    @ColumnInfo(name = "collection_names_json") val collectionNamesJson: String = "[]",
    @ColumnInfo(name = "playlist_names_json") val playlistNamesJson: String = "[]",
    @ColumnInfo(name = "genres_json") val genresJson: String = "[]",

    @ColumnInfo(name = "summary") val summary: String? = null,
    @ColumnInfo(name = "cover_path") val coverPath: String? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = System.currentTimeMillis(),
)
