package org.jellyfin.mobile.offline

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jellyfin.mobile.data.entity.DownloadEntity
import org.jellyfin.mobile.data.entity.OfflineMetadataEntity
import org.jellyfin.mobile.data.entity.OfflineReadingProgressEntity
import org.jellyfin.mobile.downloads.DownloadStatus
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaType
import java.util.Locale
import java.util.UUID

@Serializable
data class OfflineItemCard(
    val id: String,
    val downloadId: Long,
    val title: String,
    val category: String,
    val itemType: String,
    val seriesName: String? = null,
    val seasonName: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val albumName: String? = null,
    val sortOrder: Double? = null,
    val summary: String? = null,
    val genres: List<String> = emptyList(),
    val collections: List<String> = emptyList(),
    val playlists: List<String> = emptyList(),
    val coverUrl: String? = null,
    val status: String,
    val sizeBytes: Long = 0L,
    val createdAt: Long = 0L,
    val isWatchedOrRead: Boolean = false,
    val hasProgress: Boolean = false,
    val progressLabel: String? = null,
    val pendingSync: Boolean = false,
)

@Serializable
data class OfflineLibraryPayload(
    val myMedia: List<String>,
    val items: List<OfflineItemCard>,
    val pendingSyncCount: Int,
    val totalBytes: Long,
)

object OfflineLibraryOrganizer {
    private val json = Json { ignoreUnknownKeys = true }

    fun classifyCategory(item: BaseItemDto): String = when {
        OfflineBookHelper.isOfflineBookItem(item) -> {
            when (OfflineBookHelper.classifyFormat(item)) {
                OfflineBookFormat.COMIC_ARCHIVE -> "Comics & Manga"
                else -> "Books"
            }
        }
        item.type == BaseItemKind.EPISODE || item.type == BaseItemKind.SERIES || item.type == BaseItemKind.SEASON -> "TV Shows"
        item.type == BaseItemKind.MOVIE -> "Movies"
        item.type == BaseItemKind.AUDIO || item.mediaType == MediaType.AUDIO -> "Music"
        item.mediaType == MediaType.VIDEO -> "Movies"
        else -> "Other"
    }

    fun fromBaseItemDto(
        item: BaseItemDto,
        collections: List<String> = emptyList(),
        playlists: List<String> = emptyList(),
        coverPath: String? = null,
    ): OfflineMetadataEntity {
        val category = classifyCategory(item)
        val seriesName = item.seriesName?.takeIf { it.isNotBlank() }
            ?: if (OfflineBookHelper.isOfflineBookItem(item)) OfflineBookHelper.resolveSeriesGroup(item) else null

        return OfflineMetadataEntity(
            itemId = item.id,
            libraryCategory = category,
            itemType = item.type.name,
            parentSeriesId = item.seriesId?.toString() ?: item.parentId?.toString(),
            parentSeriesName = seriesName,
            seasonName = item.seasonName?.takeIf { it.isNotBlank() },
            seasonNumber = item.parentIndexNumber,
            episodeNumber = item.indexNumber,
            albumName = item.album?.takeIf { it.isNotBlank() },
            albumArtist = item.albumArtist?.takeIf { it.isNotBlank() },
            sortOrder = item.indexNumber?.toDouble(),
            collectionNamesJson = json.encodeToString(collections.distinct()),
            playlistNamesJson = json.encodeToString(playlists.distinct()),
            genresJson = json.encodeToString(item.genres.orEmpty().distinct()),
            summary = item.overview?.takeIf { it.isNotBlank() },
            coverPath = coverPath,
            updatedAt = System.currentTimeMillis(),
        )
    }

    /**
     * Returns only item IDs that are not already fully downloaded on this server,
     * preventing duplicate downloads when queueing containers or multi-selections.
     */
    fun filterAlreadyDownloaded(
        existingDownloads: Collection<DownloadEntity>,
        incomingIds: Collection<UUID>,
    ): List<UUID> {
        val alreadySaved = existingDownloads
            .filter { it.status == DownloadStatus.DOWNLOADED }
            .map { it.itemId }
            .toSet()
        return incomingIds.distinct().filterNot { it in alreadySaved }
    }

    fun decodeStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
    }

    fun buildPayload(
        downloads: List<DownloadEntity>,
        metadataById: Map<UUID, OfflineMetadataEntity>,
        progressById: Map<UUID, OfflineReadingProgressEntity>,
        sizeByDownloadId: Map<Long, Long>,
        coverUrlByDownloadId: Map<Long, String?>,
    ): OfflineLibraryPayload {
        val cards = downloads.map { download ->
            val meta = metadataById[download.itemId]
            val progress = progressById[download.itemId]
            val category = meta?.libraryCategory ?: classifyCategory(download.item)
            val isCompleted = progress?.isCompleted == true || download.item.userData?.played == true
            val hasPartialProgress = (progress != null && !progress.isCompleted && (progress.pageIndex > 0 || !progress.epubCfi.isNullOrBlank())) ||
                (download.item.userData?.playbackPositionTicks ?: 0L) > 0L
            val progressLabel = when {
                progress != null && progress.isCompleted -> "Read"
                progress != null && progress.pageIndex > 0 -> "Page ${progress.pageIndex + 1}"
                download.item.userData?.played == true -> "Watched"
                else -> null
            }

            OfflineItemCard(
                id = download.itemId.toString(),
                downloadId = download.id,
                title = download.item.name ?: download.path,
                category = category,
                itemType = meta?.itemType ?: download.item.type.name,
                seriesName = meta?.parentSeriesName ?: download.item.seriesName,
                seasonName = meta?.seasonName ?: download.item.seasonName,
                seasonNumber = meta?.seasonNumber ?: download.item.parentIndexNumber,
                episodeNumber = meta?.episodeNumber ?: download.item.indexNumber,
                albumName = meta?.albumName ?: download.item.album,
                sortOrder = meta?.sortOrder ?: download.item.indexNumber?.toDouble(),
                summary = meta?.summary ?: download.item.overview,
                genres = meta?.let { decodeStringList(it.genresJson) } ?: download.item.genres.orEmpty(),
                collections = meta?.let { decodeStringList(it.collectionNamesJson) }.orEmpty(),
                playlists = meta?.let { decodeStringList(it.playlistNamesJson) }.orEmpty(),
                coverUrl = coverUrlByDownloadId[download.id] ?: meta?.coverPath,
                status = download.status.name,
                sizeBytes = sizeByDownloadId[download.id] ?: 0L,
                createdAt = download.createdAt,
                isWatchedOrRead = isCompleted,
                hasProgress = hasPartialProgress,
                progressLabel = progressLabel,
                pendingSync = progress?.pendingSync == true,
            )
        }

        val categoryOrder = listOf("Movies", "TV Shows", "Comics & Manga", "Books", "Music", "Other")
        val presentCategories = cards
            .filter { it.status == DownloadStatus.DOWNLOADED.name }
            .map { it.category }
            .toSet()
        val myMedia = categoryOrder.filter { it in presentCategories }

        return OfflineLibraryPayload(
            myMedia = myMedia,
            items = cards,
            pendingSyncCount = progressById.values.count { it.pendingSync },
            totalBytes = sizeByDownloadId.values.sum(),
        )
    }

    fun searchItems(items: List<OfflineItemCard>, query: String): List<OfflineItemCard> {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return items
        return items.filter { card ->
            card.title.lowercase(Locale.ROOT).contains(needle) ||
                card.seriesName?.lowercase(Locale.ROOT)?.contains(needle) == true ||
                card.albumName?.lowercase(Locale.ROOT)?.contains(needle) == true ||
                card.summary?.lowercase(Locale.ROOT)?.contains(needle) == true ||
                card.genres.any { it.lowercase(Locale.ROOT).contains(needle) } ||
                card.collections.any { it.lowercase(Locale.ROOT).contains(needle) } ||
                card.playlists.any { it.lowercase(Locale.ROOT).contains(needle) }
        }
    }

    fun encodePayload(payload: OfflineLibraryPayload): String = json.encodeToString(payload)
}
