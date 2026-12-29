package org.jellyfin.mobile.offline

import org.jellyfin.mobile.data.JellyfinDatabase
import org.jellyfin.mobile.data.entity.DownloadEntity
import org.jellyfin.mobile.data.entity.OfflineHomeSnapshotEntity
import org.jellyfin.mobile.data.entity.OfflineMetadataEntity
import org.jellyfin.mobile.data.entity.OfflineReadingProgressEntity
import org.jellyfin.mobile.downloads.DownloadStatus
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaType
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class OfflineRefinementsV2Test {
    private fun fakeItem(
        id: UUID = UUID.randomUUID(),
        name: String,
        type: BaseItemKind,
        mediaType: MediaType = MediaType.UNKNOWN,
        seriesName: String? = null,
        indexNumber: Int? = null,
        parentIndexNumber: Int? = null,
    ) = BaseItemDto(
        id = id,
        name = name,
        type = type,
        mediaType = mediaType,
        seriesName = seriesName,
        indexNumber = indexNumber,
        parentIndexNumber = parentIndexNumber,
    )

    @Test
    fun `natural numeric comparator sorts volumes and decimal chapters accurately`() {
        val raw = listOf(
            "Volume 1",
            "Volume 11",
            "Volume 12",
            "Volume 2",
            "Volume 20",
            "Volume 0",
            "Volume 10",
            "Chapter 10.10",
            "Chapter 10.2",
            "Chapter 1.5",
        )
        val sorted = raw.sortedWith(NaturalOrderComparator)
        assertEquals(
            listOf(
                "Chapter 1.5",
                "Chapter 10.2",
                "Chapter 10.10",
                "Volume 0",
                "Volume 1",
                "Volume 2",
                "Volume 10",
                "Volume 11",
                "Volume 12",
                "Volume 20",
            ),
            sorted,
        )
    }

    @Test
    fun `folded continue reading surfaces next downloaded volume with zero duplicates`() {
        val v1 = UUID.randomUUID()
        val v2 = UUID.randomUUID()
        val v3 = UUID.randomUUID()
        val downloads = listOf(
            DownloadEntity(
                id = 1,
                serverId = 1,
                userId = 1,
                itemId = v1,
                path = "Vol 1",
                item = fakeItem(v1, "Volume 1", BaseItemKind.BOOK, MediaType.BOOK, seriesName = "Berserk", indexNumber = 1),
                status = DownloadStatus.DOWNLOADED,
            ),
            DownloadEntity(
                id = 2,
                serverId = 1,
                userId = 1,
                itemId = v2,
                path = "Vol 2",
                item = fakeItem(v2, "Volume 2", BaseItemKind.BOOK, MediaType.BOOK, seriesName = "Berserk", indexNumber = 2),
                status = DownloadStatus.DOWNLOADED,
            ),
            // Vol 3 exists only as ERROR (not downloaded) — must never appear in Continue Reading!
            DownloadEntity(
                id = 3,
                serverId = 1,
                userId = 1,
                itemId = v3,
                path = "Vol 3",
                item = fakeItem(v3, "Volume 3", BaseItemKind.BOOK, MediaType.BOOK, seriesName = "Berserk", indexNumber = 3),
                status = DownloadStatus.ERROR,
            ),
        )
        val progress = mapOf(
            v1 to OfflineReadingProgressEntity(
                itemId = v1,
                serverId = 1,
                userId = 1,
                isCompleted = true,
                updatedAt = 5_000L,
                lastPlayedUtc = 5_000L,
                mediaType = "Book",
            ),
        )

        val payload = OfflineLibraryOrganizer.buildPayload(
            downloads = downloads,
            metadataById = emptyMap(),
            progressById = progress,
            sizeByDownloadId = emptyMap(),
            coverUrlByDownloadId = emptyMap(),
        )

        assertEquals(1, payload.continueReading.size)
        assertEquals(v2.toString(), payload.continueReading.first().id)
    }

    @Test
    fun `payload serialization includes IsFavorite when toggled offline`() {
        val entry = OfflineReadingProgressEntity(
            itemId = UUID.randomUUID(),
            serverId = 1,
            userId = 1,
            isCompleted = true,
            isFavorite = true,
            updatedAt = 1_700_000_000_000L,
            lastPlayedUtc = 1_700_000_000_000L,
            mediaType = "Book",
        )
        val json = OfflineProgressPolicy.buildUserDataPayload(entry)
        assertTrue(json.contains("\"Played\":true"))
        assertTrue(json.contains("\"IsFavorite\":true"))
        assertTrue(json.contains("\"PlaybackPositionTicks\":0"))
    }

    @Test
    fun `two-way settings last write wins protects newer unsynced local settings`() {
        assertFalse(OfflineProgressPolicy.shouldApplyRemoteSettings(localUpdatedAtUtc = 5_000L, localPending = true, remoteUpdatedAtUtc = 4_000L))
        assertTrue(OfflineProgressPolicy.shouldApplyRemoteSettings(localUpdatedAtUtc = 5_000L, localPending = true, remoteUpdatedAtUtc = 6_000L))
        assertTrue(OfflineProgressPolicy.shouldApplyRemoteSettings(localUpdatedAtUtc = 0L, localPending = false, remoteUpdatedAtUtc = 1_000L))
    }

    @Test
    fun `migration 8 to 9 versions cleanly`() {
        assertEquals(8, JellyfinDatabase.MIGRATION_8_9.startVersion)
        assertEquals(9, JellyfinDatabase.MIGRATION_8_9.endVersion)
    }

    @Test
    fun `buildPayload populates all three folded continue rows and strips NextUp section`() {
        val epInProg = UUID.randomUUID()
        val ep1Done = UUID.randomUUID()
        val ep2Next = UUID.randomUUID()
        val bookInProg = UUID.randomUUID()
        val book1Done = UUID.randomUUID()
        val book2Next = UUID.randomUUID()
        val track1Done = UUID.randomUUID()
        val track2Next = UUID.randomUUID()
        val audioInProg = UUID.randomUUID()

        val downloads = listOf(
            // Show A: Ep 1 in progress
            DownloadEntity(
                id = 10,
                serverId = 1,
                userId = 1,
                itemId = epInProg,
                path = "Show A S01E01",
                item = fakeItem(epInProg, "Pilot", BaseItemKind.EPISODE, MediaType.VIDEO, seriesName = "Show A", parentIndexNumber = 1, indexNumber = 1),
                status = DownloadStatus.DOWNLOADED,
            ),
            // Show B: Ep 1 done, Ep 2 next
            DownloadEntity(
                id = 11,
                serverId = 1,
                userId = 1,
                itemId = ep1Done,
                path = "Show B S01E01",
                item = fakeItem(ep1Done, "Ep 1", BaseItemKind.EPISODE, MediaType.VIDEO, seriesName = "Show B", parentIndexNumber = 1, indexNumber = 1),
                status = DownloadStatus.DOWNLOADED,
            ),
            DownloadEntity(
                id = 12,
                serverId = 1,
                userId = 1,
                itemId = ep2Next,
                path = "Show B S01E02",
                item = fakeItem(ep2Next, "Ep 2", BaseItemKind.EPISODE, MediaType.VIDEO, seriesName = "Show B", parentIndexNumber = 1, indexNumber = 2),
                status = DownloadStatus.DOWNLOADED,
            ),
            // Manga A: mixed-case metadata itemType, in progress
            DownloadEntity(
                id = 13,
                serverId = 1,
                userId = 1,
                itemId = bookInProg,
                path = "MangaA/ch1.cbz",
                item = fakeItem(bookInProg, "Chapter 1", BaseItemKind.BOOK, MediaType.BOOK, seriesName = "Manga A", indexNumber = 1),
                status = DownloadStatus.DOWNLOADED,
            ),
            // Manga B: Vol 1 done, Vol 2 next (with UNKNOWN BaseItemKind fallback via .cbz path)
            DownloadEntity(
                id = 14,
                serverId = 1,
                userId = 1,
                itemId = book1Done,
                path = "MangaB/vol1.cbz",
                item = fakeItem(book1Done, "Volume 1", BaseItemKind.BOOK, MediaType.BOOK, seriesName = "Manga B", indexNumber = 1),
                status = DownloadStatus.DOWNLOADED,
            ),
            DownloadEntity(
                id = 15,
                serverId = 1,
                userId = 1,
                itemId = book2Next,
                path = "MangaB/vol2.cbz",
                item = fakeItem(book2Next, "Volume 2", BaseItemKind.BOOK, MediaType.BOOK, seriesName = "Manga B", indexNumber = 2),
                status = DownloadStatus.DOWNLOADED,
            ),
            // Album A: Track 1 done, Track 2 next
            DownloadEntity(
                id = 16,
                serverId = 1,
                userId = 1,
                itemId = track1Done,
                path = "AlbumA/01.mp3",
                item = fakeItem(track1Done, "Track 1", BaseItemKind.AUDIO, MediaType.AUDIO, indexNumber = 1).copy(album = "Album A"),
                status = DownloadStatus.DOWNLOADED,
            ),
            DownloadEntity(
                id = 17,
                serverId = 1,
                userId = 1,
                itemId = track2Next,
                path = "AlbumA/02.mp3",
                item = fakeItem(track2Next, "Track 2", BaseItemKind.AUDIO, MediaType.AUDIO, indexNumber = 2).copy(album = "Album A"),
                status = DownloadStatus.DOWNLOADED,
            ),
            // Standalone Audiobook in progress
            DownloadEntity(
                id = 18,
                serverId = 1,
                userId = 1,
                itemId = audioInProg,
                path = "Audiobook/book.m4b",
                item = fakeItem(audioInProg, "Dune", BaseItemKind.AUDIO_BOOK, MediaType.AUDIO),
                status = DownloadStatus.DOWNLOADED,
            ),
        )

        val metadata = mapOf(
            bookInProg to OfflineMetadataEntity(
                itemId = bookInProg,
                libraryCategory = "Manga",
                itemType = "Book", // mixed case from older/external metadata
                parentSeriesName = "Manga A",
            ),
        )

        val progress = mapOf(
            epInProg to OfflineReadingProgressEntity(
                itemId = epInProg,
                serverId = 1,
                userId = 1,
                positionTicks = 60_000_000L,
                durationTicks = 600_000_000L,
                updatedAt = 9_000L,
                lastPlayedUtc = 9_000L,
                mediaType = "Video",
            ),
            ep1Done to OfflineReadingProgressEntity(
                itemId = ep1Done,
                serverId = 1,
                userId = 1,
                isCompleted = true,
                updatedAt = 8_000L,
                lastPlayedUtc = 8_000L,
                mediaType = "Video",
            ),
            bookInProg to OfflineReadingProgressEntity(
                itemId = bookInProg,
                serverId = 1,
                userId = 1,
                pageIndex = 4,
                pageCount = 20,
                updatedAt = 9_000L,
                lastPlayedUtc = 9_000L,
                mediaType = "Book",
            ),
            book1Done to OfflineReadingProgressEntity(
                itemId = book1Done,
                serverId = 1,
                userId = 1,
                isCompleted = true,
                updatedAt = 8_000L,
                lastPlayedUtc = 8_000L,
                mediaType = "Book",
            ),
            audioInProg to OfflineReadingProgressEntity(
                itemId = audioInProg,
                serverId = 1,
                userId = 1,
                positionTicks = 30_000_000L,
                durationTicks = 900_000_000L,
                updatedAt = 9_000L,
                lastPlayedUtc = 9_000L,
                mediaType = "Audio",
            ),
            track1Done to OfflineReadingProgressEntity(
                itemId = track1Done,
                serverId = 1,
                userId = 1,
                isCompleted = true,
                updatedAt = 8_000L,
                lastPlayedUtc = 8_000L,
                mediaType = "Audio",
            ),
        )

        val snapshotSections = listOf(
            CachedHomeSection(id = "cw", kind = "ContinueWatching", title = "Continue Watching", enabled = true),
            CachedHomeSection(id = "nu", kind = "NextUp", title = "Next Up", enabled = true),
            CachedHomeSection(id = "cr", kind = "ContinueReading", title = "Continue Reading", enabled = true),
            CachedHomeSection(id = "cl", kind = "ContinueListening", title = "Continue Listening", enabled = true),
        )
        val snapshot = OfflineHomeSnapshotEntity(
            serverUserKey = "1:1",
            serverId = 1,
            userId = 1,
            viewsJson = "[]",
            sectionsJson = Json.encodeToString(snapshotSections),
            updatedAt = 10_000L,
        )

        val payload = OfflineLibraryOrganizer.buildPayload(
            downloads = downloads,
            metadataById = metadata,
            progressById = progress,
            sizeByDownloadId = emptyMap(),
            coverUrlByDownloadId = emptyMap(),
            homeSnapshot = snapshot,
        )

        // All 3 folded rows contain both in-progress and next-after-finished items, with zero duplicates
        assertEquals(listOf(epInProg.toString(), ep2Next.toString()), payload.continueWatching.map { it.id })
        assertEquals(listOf(bookInProg.toString(), book2Next.toString()), payload.continueReading.map { it.id })
        assertEquals(listOf(audioInProg.toString(), track2Next.toString()), payload.continueListening.map { it.id })

        // NextUp is stripped while the 3 Continue sections are preserved
        assertEquals(
            listOf("ContinueWatching", "ContinueReading", "ContinueListening"),
            payload.sections.map { it.kind },
        )

        // Encoded JSON explicitly emits all three keys
        val encoded = OfflineLibraryOrganizer.encodePayload(payload)
        assertTrue(encoded.contains("\"continueWatching\":["))
        assertTrue(encoded.contains("\"continueReading\":["))
        assertTrue(encoded.contains("\"continueListening\":["))
    }
}
