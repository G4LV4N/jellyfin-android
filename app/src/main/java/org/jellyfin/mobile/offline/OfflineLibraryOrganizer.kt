package org.jellyfin.mobile.offline

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jellyfin.mobile.data.entity.DownloadEntity
import org.jellyfin.mobile.data.entity.OfflineHomeSnapshotEntity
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
    val libraryId: String? = null,
    val librarySortOrder: Int? = null,
    val itemType: String,
    val seriesName: String? = null,
    val seasonName: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val albumName: String? = null,
    val sortOrder: Double? = null,
    val summary: String? = null,
    val genres: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val collections: List<String> = emptyList(),
    val playlists: List<String> = emptyList(),
    val premiereDate: String? = null,
    val dateAdded: String? = null,
    val readingDirection: String? = null,
    val isFavorite: Boolean = false,
    val coverUrl: String? = null,
    val status: String,
    val sizeBytes: Long = 0L,
    val createdAt: Long = 0L,
    val lastActivityUtc: Long = 0L,
    val isWatchedOrRead: Boolean = false,
    val hasProgress: Boolean = false,
    val positionTicks: Long = 0L,
    val durationTicks: Long = 0L,
    val progressLabel: String? = null,
    val pendingSync: Boolean = false,
)

@Serializable
data class OfflineLibraryPayload(
    val myMedia: List<String>,
    val sections: List<CachedHomeSection> = emptyList(),
    val items: List<OfflineItemCard>,
    val continueWatching: List<OfflineItemCard> = emptyList(),
    val continueReading: List<OfflineItemCard> = emptyList(),
    val continueListening: List<OfflineItemCard> = emptyList(),
    val pendingSyncCount: Int,
    val totalBytes: Long,
)

object OfflineLibraryOrganizer {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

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
            premiereDate = item.premiereDate?.toString(),
            dateAdded = item.dateCreated?.toString(),
            tagsJson = json.encodeToString(item.tags.orEmpty().distinct()),
            isFavorite = item.userData?.isFavorite == true,
        )
    }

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

    fun decodeViews(raw: String?): List<CachedLibraryView> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<CachedLibraryView>>(raw) }.getOrDefault(emptyList())
    }

    fun decodeSections(raw: String?): List<CachedHomeSection> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<CachedHomeSection>>(raw) }.getOrDefault(emptyList())
    }

    /**
     * Folds Next Up behavior into Continue Watching / Continue Reading / Continue Listening
     * using ONLY downloaded items (strictly 1 card per series/container; in-progress wins over next-up).
     */
    fun buildFoldedContinueRow(downloadedCards: List<OfflineItemCard>, mode: String): List<OfflineItemCard> {
        val filtered = downloadedCards.filter { card ->
            val isBook = card.itemType.equals("BOOK", ignoreCase = true)
            val isAudio = card.itemType.equals("AUDIO", ignoreCase = true) ||
                card.itemType.equals("AUDIOBOOK", ignoreCase = true)
            when (mode) {
                "reading" -> isBook
                "listening" -> isAudio
                else -> !isBook && !isAudio
            }
        }

        val result = mutableListOf<Pair<OfflineItemCard, Long>>()
        val seenKeys = mutableSetOf<String>()

        val grouped = filtered.groupBy { card ->
            when {
                !card.seriesName.isNullOrBlank() -> "series:${card.seriesName.trim().lowercase(Locale.ROOT)}"
                !card.albumName.isNullOrBlank() && mode == "listening" -> "album:${card.albumName.trim().lowercase(Locale.ROOT)}"
                else -> "item:${card.id}"
            }
        }

        for ((key, groupItems) in grouped) {
            val ordered = groupItems.sortedWith(NaturalOrderComparator::compareItems)

            val inProgress = ordered
                .filter { it.hasProgress && !it.isWatchedOrRead }
                .maxByOrNull { it.lastActivityUtc }

            if (inProgress != null && seenKeys.add(key)) {
                result.add(inProgress to inProgress.lastActivityUtc)
                continue
            }

            if (ordered.size > 1) {
                val lastFinished = ordered
                    .filter { it.isWatchedOrRead }
                    .maxByOrNull { it.lastActivityUtc }
                if (lastFinished != null && seenKeys.add(key)) {
                    val idx = ordered.indexOfFirst { it.id == lastFinished.id }
                    val nextItem = ordered.drop(idx + 1).firstOrNull { !it.isWatchedOrRead }
                    if (nextItem != null) {
                        result.add(nextItem to lastFinished.lastActivityUtc)
                    }
                }
            }
        }

        return result
            .sortedByDescending { it.second }
            .map { it.first }
    }

    fun buildPayload(
        downloads: List<DownloadEntity>,
        metadataById: Map<UUID, OfflineMetadataEntity>,
        progressById: Map<UUID, OfflineReadingProgressEntity>,
        sizeByDownloadId: Map<Long, Long>,
        coverUrlByDownloadId: Map<Long, String?>,
        homeSnapshot: OfflineHomeSnapshotEntity? = null,
    ): OfflineLibraryPayload {
        val cachedViews = decodeViews(homeSnapshot?.viewsJson)
        val hiddenViewIds = cachedViews.filter { it.hidden }.map { it.id.replace("-", "").lowercase() }.toSet()
        val viewOrderByName = cachedViews.associate { it.name.lowercase(Locale.ROOT) to it.sortOrder }

        val cards = downloads.map { download ->
            val meta = metadataById[download.itemId]
            val progress = progressById[download.itemId]

            val exactCategory = meta?.libraryName?.takeIf { it.isNotBlank() }
                ?: meta?.libraryCategory?.takeIf { it.isNotBlank() }
                ?: classifyCategory(download.item)

            val isBookLike = OfflineBookHelper.isOfflineBookItem(download.item)
            val isAudioLike = download.item.mediaType == MediaType.AUDIO ||
                download.item.type == BaseItemKind.AUDIO ||
                download.item.type == BaseItemKind.AUDIO_BOOK
            val normalizedItemType = when {
                isBookLike -> "BOOK"
                download.item.type == BaseItemKind.AUDIO_BOOK -> "AUDIOBOOK"
                isAudioLike -> "AUDIO"
                else -> meta?.itemType ?: download.item.type.name
            }
            val isCompleted = progress?.isCompleted ?: (download.item.userData?.played == true)
            val isFavorite = progress?.isFavorite ?: meta?.isFavorite ?: (download.item.userData?.isFavorite == true)

            val effectiveTicks = when {
                progress != null && progress.positionTicks > 0L -> progress.positionTicks
                progress != null && progress.pageIndex > 0 -> progress.pageIndex * OfflineProgressPolicy.BOOK_PAGE_TICKS_FACTOR
                else -> download.item.userData?.playbackPositionTicks ?: 0L
            }
            val effectiveDuration = when {
                progress != null && progress.durationTicks > 0L -> progress.durationTicks
                else -> download.item.runTimeTicks ?: 0L
            }
            val hasPartialProgress = !isCompleted && (
                (progress != null && (progress.pageIndex > 0 || !progress.epubCfi.isNullOrBlank() || progress.positionTicks > 0L)) ||
                    effectiveTicks > 0L
                )

            val progressLabel = when {
                isCompleted -> if (isBookLike) "Read" else "Watched"
                isBookLike && progress != null && progress.pageIndex > 0 -> "Page ${progress.pageIndex + 1}"
                !isBookLike && effectiveTicks > 0L && effectiveDuration > 0L -> {
                    val pct = ((effectiveTicks.toDouble() / effectiveDuration.toDouble()) * 100.0).toInt().coerceIn(1, 99)
                    "$pct%"
                }
                effectiveTicks > 0L -> "In Progress"
                else -> null
            }

            OfflineItemCard(
                id = download.itemId.toString(),
                downloadId = download.id,
                title = download.item.name ?: download.path,
                category = exactCategory,
                libraryId = meta?.libraryId,
                librarySortOrder = meta?.librarySortOrder ?: viewOrderByName[exactCategory.lowercase(Locale.ROOT)],
                itemType = normalizedItemType,
                seriesName = meta?.parentSeriesName ?: download.item.seriesName,
                seasonName = meta?.seasonName ?: download.item.seasonName,
                seasonNumber = meta?.seasonNumber ?: download.item.parentIndexNumber,
                episodeNumber = meta?.episodeNumber ?: download.item.indexNumber,
                albumName = meta?.albumName ?: download.item.album,
                sortOrder = meta?.sortOrder ?: download.item.indexNumber?.toDouble(),
                summary = meta?.summary ?: download.item.overview,
                genres = meta?.let { decodeStringList(it.genresJson) } ?: download.item.genres.orEmpty(),
                tags = meta?.let { decodeStringList(it.tagsJson) } ?: download.item.tags.orEmpty(),
                collections = meta?.let { decodeStringList(it.collectionNamesJson) }.orEmpty(),
                playlists = meta?.let { decodeStringList(it.playlistNamesJson) }.orEmpty(),
                premiereDate = meta?.premiereDate ?: download.item.premiereDate?.toString(),
                dateAdded = meta?.dateAdded ?: download.item.dateCreated?.toString(),
                readingDirection = meta?.readingDirection,
                isFavorite = isFavorite,
                coverUrl = coverUrlByDownloadId[download.id] ?: meta?.coverPath,
                status = download.status.name,
                sizeBytes = sizeByDownloadId[download.id] ?: 0L,
                createdAt = download.createdAt,
                lastActivityUtc = maxOf(progress?.lastPlayedUtc ?: 0L, progress?.updatedAt ?: 0L),
                isWatchedOrRead = isCompleted,
                hasProgress = hasPartialProgress,
                positionTicks = effectiveTicks,
                durationTicks = effectiveDuration,
                progressLabel = progressLabel,
                pendingSync = progress?.pendingSync == true,
            )
        }.sortedWith(NaturalOrderComparator::compareItems)

        val downloadedCards = cards.filter { it.status == DownloadStatus.DOWNLOADED.name }

        val visiblePresent = downloadedCards
            .filter { card ->
                val normLibId = card.libraryId?.replace("-", "")?.lowercase()
                normLibId == null || normLibId !in hiddenViewIds
            }
            .groupBy { it.category }

        val fallbackOrder = listOf("Movies", "TV Shows", "Comics & Manga", "Books", "Music", "Other")
        val myMedia = visiblePresent.keys.sortedWith(
            compareBy<String>(
                { cat -> viewOrderByName[cat.lowercase(Locale.ROOT)] ?: visiblePresent[cat]?.firstNotNullOfOrNull { it.librarySortOrder } ?: Int.MAX_VALUE },
                { cat -> fallbackOrder.indexOf(cat).let { if (it == -1) 99 else it } },
                { it.lowercase(Locale.ROOT) },
            ),
        )

        val cachedSections = decodeSections(homeSnapshot?.sectionsJson)
            .filter { it.enabled && !it.kind.equals("NextUp", ignoreCase = true) }

        return OfflineLibraryPayload(
            myMedia = myMedia,
            sections = cachedSections,
            items = cards,
            continueWatching = buildFoldedContinueRow(downloadedCards, "watching"),
            continueReading = buildFoldedContinueRow(downloadedCards, "reading"),
            continueListening = buildFoldedContinueRow(downloadedCards, "listening"),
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
                card.category.lowercase(Locale.ROOT).contains(needle) ||
                card.summary?.lowercase(Locale.ROOT)?.contains(needle) == true ||
                card.genres.any { it.lowercase(Locale.ROOT).contains(needle) } ||
                card.tags.any { it.lowercase(Locale.ROOT).contains(needle) } ||
                card.collections.any { it.lowercase(Locale.ROOT).contains(needle) } ||
                card.playlists.any { it.lowercase(Locale.ROOT).contains(needle) }
        }
    }

    fun encodePayload(payload: OfflineLibraryPayload): String = json.encodeToString(payload)
}
