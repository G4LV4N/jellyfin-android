package org.jellyfin.mobile.offline

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * Manages app-private offline storage for downloaded books, PDFs, and pre-extracted comic pages.
 *
 * App-private storage is intentionally used instead of Storage Access Framework (SAF) for comics
 * and books because it is far faster for hundreds of small page images, requires no storage
 * permissions, and keeps page images completely hidden from the device Photos/Gallery app
 * (reinforced with `.nomedia` marker files).
 */
class OfflineBookStorage(private val context: Context) {
    val rootDir: File
        get() = File(context.filesDir, ROOT_FOLDER_NAME).apply {
            if (!exists()) mkdirs()
            ensureNoMedia(this)
        }

    fun getItemDir(itemId: UUID): File = File(rootDir, itemId.toString()).apply {
        if (!exists()) mkdirs()
        ensureNoMedia(this)
    }

    fun getPagesDir(itemId: UUID): File = File(getItemDir(itemId), PAGES_FOLDER_NAME).apply {
        if (!exists()) mkdirs()
        ensureNoMedia(this)
    }

    fun getManifestFile(itemId: UUID): File = File(getItemDir(itemId), MANIFEST_FILE_NAME)

    fun getPrimaryImageFile(itemId: UUID): File = File(getItemDir(itemId), PRIMARY_IMAGE_FILE_NAME)

    fun getRawBookFile(itemId: UUID, fileName: String): File = File(getItemDir(itemId), fileName)

    fun getPageFile(itemId: UUID, pageIndex: Int): File =
        File(getPagesDir(itemId), OfflineBookHelper.pageFileName(pageIndex, "jpg"))

    fun findLocalFile(itemId: UUID, relativePath: String): File? {
        val base = File(rootDir, itemId.toString()).canonicalFile
        val candidate = File(base, relativePath).canonicalFile
        // Prevent path traversal outside the item's offline directory
        if (!candidate.path.startsWith(base.path + File.separator)) return null
        return candidate.takeIf { it.isFile }
    }

    fun detectOfflineMode(itemId: UUID): String? {
        val itemDir = File(rootDir, itemId.toString())
        if (!itemDir.exists()) return null
        if (File(itemDir, MANIFEST_FILE_NAME).isFile) return "comic"
        val files = itemDir.listFiles().orEmpty()
        if (files.any { it.isFile && it.extension.equals("pdf", ignoreCase = true) }) return "pdf"
        if (files.any { it.isFile && it.extension.equals("epub", ignoreCase = true) }) return "epub"
        return null
    }

    fun findBookFileByExtension(itemId: UUID, extension: String): File? {
        val itemDir = File(rootDir, itemId.toString())
        return itemDir.listFiles()?.firstOrNull {
            it.isFile && it.extension.equals(extension, ignoreCase = true)
        }
    }

    fun deleteItemFiles(itemId: UUID): Boolean {
        val itemDir = File(rootDir, itemId.toString())
        return !itemDir.exists() || itemDir.deleteRecursively()
    }

    fun clearAll(): Boolean {
        val root = File(context.filesDir, ROOT_FOLDER_NAME)
        val deleted = !root.exists() || root.deleteRecursively()
        rootDir // Recreate root with .nomedia
        return deleted
    }

    fun totalSizeBytes(): Long {
        val root = File(context.filesDir, ROOT_FOLDER_NAME)
        if (!root.exists()) return 0L
        return root.walkTopDown().filter { it.isFile && it.name != NOMEDIA_FILE_NAME }.sumOf { it.length() }
    }

    private fun ensureNoMedia(dir: File) {
        val marker = File(dir, NOMEDIA_FILE_NAME)
        if (!marker.exists()) {
            runCatching { marker.createNewFile() }
        }
    }

    companion object {
        const val ROOT_FOLDER_NAME = "offline_books"
        const val PAGES_FOLDER_NAME = "pages"
        const val MANIFEST_FILE_NAME = "pages.json"
        const val PRIMARY_IMAGE_FILE_NAME = "primary.webp"
        const val NOMEDIA_FILE_NAME = ".nomedia"
    }
}
