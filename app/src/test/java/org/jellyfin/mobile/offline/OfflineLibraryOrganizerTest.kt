package org.jellyfin.mobile.offline

import org.jellyfin.mobile.data.JellyfinDatabase
import org.jellyfin.mobile.data.entity.DownloadEntity
import org.jellyfin.mobile.data.entity.OfflineMetadataEntity
import org.jellyfin.mobile.data.entity.OfflineReadingProgressEntity
import org.jellyfin.mobile.downloads.DownloadStatus
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class OfflineLibraryOrganizerTest {
    private fun fakeItem(
        id: UUID = UUID.randomUUID(),
        name: String,
        type: BaseItemKind,
        mediaType: MediaType = MediaType.UNKNOWN,
        path: String? = null,
        seriesName: String? = null,
        genres: List<String>? = null,
        overview: String? = null,
    ) = BaseItemDto(
        id = id,
        name = name,
        type = type,
        mediaType = mediaType,
        path = path,
        seriesName = seriesName,
        genres = genres,
        overview = overview,
    )

    @Test
    fun `filterAlreadyDownloaded skips saved items and deduplicates incoming ids`() {
        val savedId = UUID.randomUUID()
        val failedId = UUID.randomUUID()
        val newId = UUID.randomUUID()

        val existing = listOf(
            DownloadEntity(
                id = 1,
                serverId = 1,
                userId = 1,
                itemId = savedId,
                path = "Saved Movie",
                item = fakeItem(savedId, "Saved Movie", BaseItemKind.MOVIE, MediaType.VIDEO),
                status = DownloadStatus.DOWNLOADED,
            ),
            DownloadEntity(
                id = 2,
                serverId = 1,
                userId = 1,
                itemId = failedId,
                path = "Failed Comic",
                item = fakeItem(failedId, "Failed Comic", BaseItemKind.BOOK, MediaType.BOOK, "comic.cbz"),
                status = DownloadStatus.ERROR,
            ),
        )

        val result = OfflineLibraryOrganizer.filterAlreadyDownloaded(existing, listOf(savedId, failedId, newId, newId))
        assertEquals(listOf(failedId, newId), result)
    }

    @Test
    fun `buildPayload groups legacy downloads without metadata rows cleanly`() {
        val movieId = UUID.randomUUID()
        val comicId = UUID.randomUUID()
        val downloads = listOf(
            DownloadEntity(
                id = 10,
                serverId = 1,
                userId = 1,
                itemId = movieId,
                path = "Movie A",
                item = fakeItem(movieId, "Movie A", BaseItemKind.MOVIE, MediaType.VIDEO),
                status = DownloadStatus.DOWNLOADED,
            ),
            DownloadEntity(
                id = 11,
                serverId = 1,
                userId = 1,
                itemId = comicId,
                path = "Chapter 1",
                item = fakeItem(comicId, "Chapter 1", BaseItemKind.BOOK, MediaType.BOOK, "/Manga/OnePiece/ch1.cbz"),
                status = DownloadStatus.DOWNLOADED,
            ),
        )
        val progress = mapOf(
            comicId to OfflineReadingProgressEntity(
                itemId = comicId,
                serverId = 1,
                userId = 1,
                pageIndex = 4,
                isCompleted = false,
                pendingSync = true,
            ),
        )

        val payload = OfflineLibraryOrganizer.buildPayload(
            downloads = downloads,
            metadataById = emptyMap(),
            progressById = progress,
            sizeByDownloadId = mapOf(10L to 1000L, 11L to 500L),
            coverUrlByDownloadId = emptyMap(),
        )

        assertEquals(listOf("Movies", "Comics & Manga"), payload.myMedia)
        assertEquals(1, payload.pendingSyncCount)
        assertEquals(1500L, payload.totalBytes)
        val comicCard = payload.items.first { it.id == comicId.toString() }
        assertTrue(comicCard.hasProgress)
        assertTrue(comicCard.pendingSync)
        assertEquals("Page 5", comicCard.progressLabel)
    }

    @Test
    fun `searchItems matches title series genres collections and playlists`() {
        val id = UUID.randomUUID()
        val download = DownloadEntity(
            id = 1,
            serverId = 1,
            userId = 1,
            itemId = id,
            path = "Vol 1",
            item = fakeItem(id, "Vol 1", BaseItemKind.BOOK, MediaType.BOOK, "vol1.cbz"),
            status = DownloadStatus.DOWNLOADED,
        )
        val meta = OfflineMetadataEntity(
            itemId = id,
            libraryCategory = "Comics & Manga",
            itemType = "BOOK",
            parentSeriesName = "Vagabond",
            genresJson = """["Samurai","Historical"]""",
            collectionNamesJson = """["Favorites Collection"]""",
            playlistNamesJson = """["Weekend Reading"]""",
            summary = "Story of Musashi Miyamoto",
        )
        val payload = OfflineLibraryOrganizer.buildPayload(
            downloads = listOf(download),
            metadataById = mapOf(id to meta),
            progressById = emptyMap(),
            sizeByDownloadId = emptyMap(),
            coverUrlByDownloadId = emptyMap(),
        )

        assertEquals(1, OfflineLibraryOrganizer.searchItems(payload.items, "vagabond").size)
        assertEquals(1, OfflineLibraryOrganizer.searchItems(payload.items, "historical").size)
        assertEquals(1, OfflineLibraryOrganizer.searchItems(payload.items, "favorites collection").size)
        assertEquals(1, OfflineLibraryOrganizer.searchItems(payload.items, "weekend reading").size)
        assertEquals(0, OfflineLibraryOrganizer.searchItems(payload.items, "sci-fi").size)
    }

    @Test
    fun `migration 6 to 7 versions cleanly`() {
        assertEquals(6, JellyfinDatabase.MIGRATION_6_7.startVersion)
        assertEquals(7, JellyfinDatabase.MIGRATION_6_7.endVersion)
        assertFalse(JellyfinDatabase.MIGRATION_6_7.startVersion >= JellyfinDatabase.MIGRATION_6_7.endVersion)
    }
}
