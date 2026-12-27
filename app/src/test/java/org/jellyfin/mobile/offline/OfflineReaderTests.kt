package org.jellyfin.mobile.offline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OfflineReaderTests {
    @Test
    fun `parsePagesResponse handles PascalCase manga payload`() {
        val raw = """
            {
              "ItemId": "11111111-1111-1111-1111-111111111111",
              "PageCount": 2,
              "ReadingDirection": "RightToLeft",
              "IsManga": true,
              "Pages": [
                { "Index": 1, "FileName": "02.png", "Width": 800, "Height": 1200, "ContentType": "image/png", "SizeBytes": 2048 },
                { "Index": 0, "FileName": "01.jpg", "Width": 800, "Height": 1200, "ContentType": "image/jpeg", "SizeBytes": 1024 }
              ]
            }
        """.trimIndent()

        val parsed = ComicManifestParser.parsePagesResponse(raw, "fallback")
        assertNotNull(parsed)
        assertEquals(2, parsed!!.pageCount)
        assertEquals(OfflineReadingDirection.RIGHT_TO_LEFT, parsed.readingDirection)
        assertTrue(parsed.isManga)
        assertEquals(0, parsed.pages[0].index)
        assertEquals("page_0000.jpg", parsed.pages[0].localFile)
        assertEquals(1, parsed.pages[1].index)
        assertEquals("page_0001.jpg", parsed.pages[1].localFile)
    }

    @Test
    fun `parsePagesResponse handles camelCase integer direction and rejects empty pages`() {
        val valid = """
            {
              "itemId": "abc",
              "pageCount": 1,
              "readingDirection": 1,
              "pages": [{ "index": 0, "fileName": "cover.webp" }]
            }
        """.trimIndent()
        val parsed = ComicManifestParser.parsePagesResponse(valid, "fallback")
        assertNotNull(parsed)
        assertEquals(OfflineReadingDirection.RIGHT_TO_LEFT, parsed!!.readingDirection)
        assertTrue(parsed.isManga)

        val empty = """{ "PageCount": 0, "Pages": [] }"""
        assertNull(ComicManifestParser.parsePagesResponse(empty, "fallback"))
        assertNull(ComicManifestParser.parsePagesResponse("not json", "fallback"))
    }

    @Test
    fun `manifest encode and decode round-trips cleanly`() {
        val manifest = OfflineComicManifest(
            itemId = "22222222-2222-2222-2222-222222222222",
            title = "Akira Vol 1",
            seriesName = "Akira",
            pageCount = 1,
            readingDirection = OfflineReadingDirection.RIGHT_TO_LEFT,
            isManga = true,
            numberText = "1",
            volume = 1,
            pages = listOf(
                OfflineComicPage(
                    index = 0,
                    fileName = "001.jpg",
                    localFile = OfflineBookHelper.pageFileName(0),
                    width = 1200,
                    height = 1800,
                ),
            ),
        )

        val encoded = ComicManifestParser.encodeManifest(manifest)
        val decoded = ComicManifestParser.decodeManifest(encoded)
        assertEquals(manifest, decoded)
    }

    @Test
    fun `parseSeriesItemIds filters unread items correctly`() {
        val raw = """
            {
              "SeriesName": "Demo",
              "Items": [
                { "Id": "id-1", "IsRead": true },
                { "Id": "id-2", "IsRead": false },
                { "Id": "id-3", "Played": false }
              ]
            }
        """.trimIndent()

        assertEquals(listOf("id-1", "id-2", "id-3"), ComicManifestParser.parseSeriesItemIds(raw, unreadOnly = false))
        assertEquals(listOf("id-2", "id-3"), ComicManifestParser.parseSeriesItemIds(raw, unreadOnly = true))
    }

    @Test
    fun `OfflineBookHelper indexes pages and classifies extensions`() {
        assertEquals("page_0000.jpg", OfflineBookHelper.pageFileName(0))
        assertEquals("page_0012.jpg", OfflineBookHelper.pageFileName(12))
        assertEquals("page_0000.png", OfflineBookHelper.pageFileName(-3, "png"))

        assertTrue(OfflineBookHelper.isComicExtension("cbz"))
        assertTrue(OfflineBookHelper.isComicExtension("CBR"))
        assertTrue(OfflineBookHelper.isComicExtension("cb7"))
        assertTrue(OfflineBookHelper.isComicExtension("cbt"))
        assertFalse(OfflineBookHelper.isComicExtension("epub"))
        assertTrue(OfflineBookHelper.isEpubExtension("EPUB"))
        assertTrue(OfflineBookHelper.isPdfExtension("pdf"))

        assertEquals("My_Book.epub", OfflineBookHelper.sanitizeFileName("/books/My:Book.epub", "fallback.epub"))
    }

    @Test
    fun `OfflineProgressPolicy marks completion and compares timestamps`() {
        assertFalse(OfflineProgressPolicy.shouldMarkCompleted(pageIndex = 4, pageCount = 10, explicitCompleted = false))
        assertTrue(OfflineProgressPolicy.shouldMarkCompleted(pageIndex = 9, pageCount = 10, explicitCompleted = false))
        assertTrue(OfflineProgressPolicy.shouldMarkCompleted(pageIndex = 2, pageCount = 10, explicitCompleted = true))

        assertTrue(OfflineProgressPolicy.shouldOverwrite(existingUpdatedAt = null, incomingUpdatedAt = 100L))
        assertTrue(OfflineProgressPolicy.shouldOverwrite(existingUpdatedAt = 100L, incomingUpdatedAt = 150L))
        assertFalse(OfflineProgressPolicy.shouldOverwrite(existingUpdatedAt = 200L, incomingUpdatedAt = 150L))
    }
}
