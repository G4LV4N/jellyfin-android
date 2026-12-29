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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class OfflineRefinementsTest {
    private fun fakeItem(
        id: UUID = UUID.randomUUID(),
        name: String,
        type: BaseItemKind,
        mediaType: MediaType = MediaType.UNKNOWN,
        path: String? = null,
    ) = BaseItemDto(
        id = id,
        name = name,
        type = type,
        mediaType = mediaType,
        path = path,
    )

    @Test
    fun `exact server library name overrides fallback Comics and Manga category and respects hidden views`() {
        val mangaId = UUID.randomUUID()
        val hiddenColId = UUID.randomUUID()
        val movieId = UUID.randomUUID()

        val downloads = listOf(
            DownloadEntity(
                id = 1,
                serverId = 1,
                userId = 1,
                itemId = mangaId,
                path = "Ch 1",
                item = fakeItem(mangaId, "Berserk Ch 1", BaseItemKind.BOOK, MediaType.BOOK, "/Manga/Berserk/ch1.cbz"),
                status = DownloadStatus.DOWNLOADED,
            ),
            DownloadEntity(
                id = 2,
                serverId = 1,
                userId = 1,
                itemId = hiddenColId,
                path = "Hidden Item",
                item = fakeItem(hiddenColId, "Collection Item", BaseItemKind.MOVIE, MediaType.VIDEO),
                status = DownloadStatus.DOWNLOADED,
            ),
            DownloadEntity(
                id = 3,
                serverId = 1,
                userId = 1,
                itemId = movieId,
                path = "Legacy Movie",
                item = fakeItem(movieId, "Legacy Movie", BaseItemKind.MOVIE, MediaType.VIDEO),
                status = DownloadStatus.DOWNLOADED,
            ),
        )

        val meta = mapOf(
            mangaId to OfflineMetadataEntity(
                itemId = mangaId,
                libraryCategory = "Manga",
                itemType = "BOOK",
                libraryId = "11111111-1111-1111-1111-111111111111",
                libraryName = "Manga",
                librarySortOrder = 1,
            ),
            hiddenColId to OfflineMetadataEntity(
                itemId = hiddenColId,
                libraryCategory = "Collections",
                itemType = "MOVIE",
                libraryId = "22222222-2222-2222-2222-222222222222",
                libraryName = "Collections",
                librarySortOrder = 0,
            ),
        )

        val snapshot = OfflineHomeSnapshotEntity(
            serverUserKey = "1:1",
            serverId = 1,
            userId = 1,
            viewsJson = """
                [
                    {"id":"22222222-2222-2222-2222-222222222222","name":"Collections","sortOrder":0,"hidden":true},
                    {"id":"11111111-1111-1111-1111-111111111111","name":"Manga","sortOrder":1,"hidden":false}
                ]
            """.trimIndent(),
            sectionsJson = """[{"id":"sec1","kind":"ContinueReading","title":"Continue Reading","enabled":true,"limit":12}]""",
        )

        val payload = OfflineLibraryOrganizer.buildPayload(
            downloads = downloads,
            metadataById = meta,
            progressById = emptyMap(),
            sizeByDownloadId = emptyMap(),
            coverUrlByDownloadId = emptyMap(),
            homeSnapshot = snapshot,
        )

        // Exact server name "Manga" used instead of "Comics & Manga"; hidden "Collections" excluded from My Media bar; legacy fallback kept.
        assertEquals(listOf("Manga", "Movies"), payload.myMedia)
        assertEquals(1, payload.sections.size)
        assertEquals("Manga", payload.items.first { it.id == mangaId.toString() }.category)
    }

    @Test
    fun `progress payload uses page ticks for books and position ticks for video`() {
        val bookEntry = OfflineReadingProgressEntity(
            itemId = UUID.randomUUID(),
            serverId = 1,
            userId = 1,
            pageIndex = 3,
            pageCount = 20,
            isCompleted = false,
            updatedAt = 1_700_000_000_000L,
            mediaType = "Book",
            lastPlayedUtc = 1_700_000_000_000L,
        )
        assertEquals(30_000L, OfflineProgressPolicy.computeReportedTicks(bookEntry))
        val bookJson = OfflineProgressPolicy.buildUserDataPayload(bookEntry)
        assertTrue(bookJson.contains("\"PlaybackPositionTicks\":30000"))
        assertTrue(bookJson.contains("\"Played\":false"))
        assertTrue(bookJson.contains("\"LastPlayedDate\":"))

        val videoEntry = OfflineReadingProgressEntity(
            itemId = UUID.randomUUID(),
            serverId = 1,
            userId = 1,
            isCompleted = false,
            updatedAt = 1_700_000_000_000L,
            mediaType = "Video",
            positionTicks = 600_000_000L,
            durationTicks = 3_600_000_000L,
            lastPlayedUtc = 1_700_000_000_000L,
        )
        assertEquals(600_000_000L, OfflineProgressPolicy.computeReportedTicks(videoEntry))
        assertTrue(OfflineProgressPolicy.shouldMarkVideoCompleted(3_300_000_000L, 3_600_000_000L, false))
        assertFalse(OfflineProgressPolicy.shouldMarkVideoCompleted(600_000_000L, 3_600_000_000L, false))
    }

    @Test
    fun `last write wins protects newer unsynced offline progress from older server state`() {
        val localPending = OfflineReadingProgressEntity(
            itemId = UUID.randomUUID(),
            serverId = 1,
            userId = 1,
            pageIndex = 10,
            updatedAt = 2_000L,
            pendingSync = true,
        )
        // Older server state must NOT overwrite newer unsynced local entry
        assertFalse(OfflineProgressPolicy.shouldApplyRemote(localPending, 1_500L))
        // Strictly newer server state wins
        assertTrue(OfflineProgressPolicy.shouldApplyRemote(localPending, 2_500L))
        // Null local accepts remote
        assertTrue(OfflineProgressPolicy.shouldApplyRemote(null, 1_000L))
    }

    @Test
    fun `migration 7 to 8 versions cleanly`() {
        assertEquals(7, JellyfinDatabase.MIGRATION_7_8.startVersion)
        assertEquals(8, JellyfinDatabase.MIGRATION_7_8.endVersion)
    }
}
