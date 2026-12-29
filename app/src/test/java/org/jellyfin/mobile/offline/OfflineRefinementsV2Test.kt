package org.jellyfin.mobile.offline

import org.jellyfin.mobile.data.JellyfinDatabase
import org.jellyfin.mobile.data.entity.DownloadEntity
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
}
