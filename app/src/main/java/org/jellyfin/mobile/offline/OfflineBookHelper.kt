package org.jellyfin.mobile.offline

import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaType
import java.util.Locale

enum class OfflineBookFormat {
    COMIC_ARCHIVE,
    PDF,
    EPUB,
    OTHER_BOOK,
}

object OfflineBookHelper {
    private val comicExtensions = setOf("cbz", "cbr", "cb7", "cbt")
    private val epubExtensions = setOf("epub")
    private val pdfExtensions = setOf("pdf")
    private val allBookExtensions = comicExtensions + epubExtensions + pdfExtensions + setOf("mobi", "azw", "azw3")

    fun extractExtension(pathOrName: String?): String? {
        if (pathOrName.isNullOrBlank()) return null
        val fileName = pathOrName.substringAfterLast('/').substringAfterLast('\\')
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        return fileName.substring(dot + 1).lowercase(Locale.ROOT)
    }

    fun isComicExtension(ext: String?): Boolean = ext?.lowercase(Locale.ROOT) in comicExtensions

    fun isEpubExtension(ext: String?): Boolean = ext?.lowercase(Locale.ROOT) in epubExtensions

    fun isPdfExtension(ext: String?): Boolean = ext?.lowercase(Locale.ROOT) in pdfExtensions

    fun classifyFormat(item: BaseItemDto): OfflineBookFormat {
        val ext = extractExtension(item.path) ?: extractExtension(item.name)
        return when {
            isComicExtension(ext) -> OfflineBookFormat.COMIC_ARCHIVE
            isPdfExtension(ext) -> OfflineBookFormat.PDF
            isEpubExtension(ext) -> OfflineBookFormat.EPUB
            else -> OfflineBookFormat.OTHER_BOOK
        }
    }

    fun isOfflineBookItem(item: BaseItemDto): Boolean {
        if (item.mediaType == MediaType.BOOK || item.type == BaseItemKind.BOOK) return true
        val ext = extractExtension(item.path)
        return ext != null && ext in allBookExtensions
    }

    fun pageFileName(index: Int, extension: String = "jpg"): String {
        val safeIndex = index.coerceAtLeast(0)
        val cleanExt = extension.trimStart('.').lowercase(Locale.ROOT).ifEmpty { "jpg" }
        return "page_${safeIndex.toString().padStart(4, '0')}.$cleanExt"
    }

    /**
     * Resolves a human-friendly series group name for books and comics.
     * Falls back to `Standalone` when the item has no series metadata.
     */
    fun resolveSeriesGroup(item: BaseItemDto): String {
        val explicitSeries = item.seriesName?.trim()
        if (!explicitSeries.isNullOrEmpty()) return explicitSeries

        val path = item.path ?: return "Standalone"
        val normalized = path.replace('\\', '/')
        val segments = normalized.split('/').filter { it.isNotBlank() }
        return if (segments.size >= 2) segments[segments.size - 2] else "Standalone"
    }

    fun sanitizeFileName(raw: String, fallback: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
        return base.ifEmpty { fallback }
    }
}
