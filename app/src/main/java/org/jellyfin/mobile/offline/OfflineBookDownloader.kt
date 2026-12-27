package org.jellyfin.mobile.offline

import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.entity.DownloadFileEntity
import org.jellyfin.mobile.data.entity.DownloadFiles
import org.jellyfin.mobile.downloads.DownloadFileType
import org.jellyfin.mobile.downloads.DownloadStatus
import org.jellyfin.mobile.downloads.FileDownloader
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.jellyfin.sdk.model.api.ImageFormat
import org.jellyfin.sdk.model.api.ImageType
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import kotlin.coroutines.coroutineContext

/**
 * Handles offline downloads for books, PDFs, and comics/manga inside app-private storage.
 *
 * - Comics/Manga (`cbz`, `cbr`, `cb7`, `cbt`): fetches `pages.json` + pre-extracted JPEG pages
 *   from Jellyfin's `/Books/{itemId}/Pages` API (skipping valid existing pages so cancel/retry
 *   resumes immediately). Falls back cleanly to raw archive download if a server lacks those routes.
 * - EPUB / PDF: downloads the raw file with HTTP `Range` resume via [FileDownloader].
 */
class OfflineBookDownloader(
    private val storage: OfflineBookStorage,
    private val downloadDao: DownloadDao,
    private val okHttpClient: OkHttpClient,
    private val fileDownloader: FileDownloader,
) {
    suspend fun downloadBookOrComic(
        api: ApiClient,
        downloadWithFiles: DownloadFiles,
        progressCallback: FileDownloader.ProgressCallback,
    ) = withContext(Dispatchers.IO) {
        val item = downloadWithFiles.download.item
        val itemId = item.id
        val downloadId = downloadWithFiles.download.id
        val itemDir = storage.getItemDir(itemId)

        // 1. Download primary cover image if available
        downloadCoverIfAvailable(api, downloadWithFiles)

        // 2. For comic archives, prefer pre-extracted pages.json + page images
        val format = OfflineBookHelper.classifyFormat(item)
        if (format == OfflineBookFormat.COMIC_ARCHIVE) {
            val pagesResult = fetchComicPages(api, itemId.toString())
            if (pagesResult != null) {
                downloadComicPages(api, downloadWithFiles, pagesResult, progressCallback)
                return@withContext
            }
            Timber.i("Server lacks /Books/%s/Pages; falling back to raw archive download", itemId)
        }

        // 3. Raw file download (EPUB, PDF, or fallback archive) with HTTP Range resume
        val fallbackName = "book.${OfflineBookHelper.extractExtension(item.path) ?: "bin"}"
        val fileName = OfflineBookHelper.sanitizeFileName(item.path.orEmpty(), fallbackName)
        val targetFile = File(itemDir, fileName)
        val fileEntity = upsertFileEntity(
            existing = downloadWithFiles.files.firstOrNull { it.type == DownloadFileType.ITEM },
            downloadId = downloadId,
            type = DownloadFileType.ITEM,
            file = targetFile,
        )

        downloadDao.updateFile(fileEntity.copy(status = DownloadStatus.DOWNLOADING))
        val remoteUri = Uri.parse(api.libraryApi.getDownloadUrl(itemId))

        try {
            val pfd = ParcelFileDescriptor.open(
                targetFile,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE,
            )
            fileDownloader.downloadAndSave(
                api = api,
                from = remoteUri,
                to = pfd,
                progressCallback = progressCallback,
            )
            downloadDao.updateFile(
                fileEntity.copy(
                    size = targetFile.length(),
                    status = DownloadStatus.DOWNLOADED,
                ),
            )
        } catch (e: IOException) {
            downloadDao.updateFile(fileEntity.copy(status = DownloadStatus.QUEUED))
            throw e
        } catch (e: Exception) {
            downloadDao.updateFile(fileEntity.copy(status = DownloadStatus.ERROR))
            throw e
        }
    }

    suspend fun fetchSeriesItemIds(
        api: ApiClient,
        seriesName: String,
        unreadOnly: Boolean,
    ): List<String> = withContext(Dispatchers.IO) {
        val baseUrl = api.baseUrl?.trimEnd('/') ?: return@withContext emptyList()
        val encodedName = URLEncoder.encode(seriesName, "UTF-8").replace("+", "%20")
        val url = "$baseUrl/Books/Series/$encodedName"
        val body = executeAuthorizedGetString(api, url) ?: return@withContext emptyList()
        ComicManifestParser.parseSeriesItemIds(body, unreadOnly)
    }

    private suspend fun downloadComicPages(
        api: ApiClient,
        downloadWithFiles: DownloadFiles,
        payload: RemoteBookPagesPayload,
        progressCallback: FileDownloader.ProgressCallback,
    ) {
        val item = downloadWithFiles.download.item
        val itemId = item.id
        val downloadId = downloadWithFiles.download.id
        val baseUrl = api.baseUrl?.trimEnd('/') ?: error("Missing server baseUrl")
        val authHeader = buildAuthHeader(api)

        // Fetch extended metadata best-effort (reading direction, story arc, imprint, volume)
        val extMeta = executeAuthorizedGetString(api, "$baseUrl/Books/$itemId/ExtendedMetadata")
            ?.let(ComicManifestParser::parseExtendedMetadata)

        val manifest = OfflineComicManifest(
            itemId = itemId.toString(),
            title = item.name ?: itemId.toString(),
            seriesName = OfflineBookHelper.resolveSeriesGroup(item).takeIf { it != "Standalone" },
            pageCount = payload.pages.size,
            readingDirection = payload.readingDirection,
            isManga = payload.isManga,
            numberText = extMeta?.let { with(ComicManifestParser) { it.stringIgnoreCase("numberText") } },
            volume = extMeta?.let { with(ComicManifestParser) { it.intIgnoreCase("volume") } },
            storyArc = extMeta?.let { with(ComicManifestParser) { it.stringIgnoreCase("storyArc") } },
            imprint = extMeta?.let { with(ComicManifestParser) { it.stringIgnoreCase("imprint") } },
            ageRating = extMeta?.let { with(ComicManifestParser) { it.stringIgnoreCase("ageRating") } },
            pages = payload.pages,
        )

        val manifestFile = storage.getManifestFile(itemId)
        val manifestEntity = upsertFileEntity(
            existing = downloadWithFiles.files.firstOrNull { it.type == DownloadFileType.ITEM },
            downloadId = downloadId,
            type = DownloadFileType.ITEM,
            file = manifestFile,
        )
        downloadDao.updateFile(manifestEntity.copy(status = DownloadStatus.DOWNLOADING))

        val pagesDir = storage.getPagesDir(itemId)
        val totalPages = payload.pages.size.coerceAtLeast(1)
        var totalBytes = 0L

        for ((idx, page) in payload.pages.withIndex()) {
            coroutineContext.ensureActive()
            val pageFile = File(pagesDir, page.localFile)
            if (!pageFile.exists() || pageFile.length() == 0L) {
                downloadPageWithRetry(
                    url = "$baseUrl/Books/$itemId/Pages/${page.index}?format=jpg",
                    authHeader = authHeader,
                    target = pageFile,
                )
            }
            totalBytes += pageFile.length()
            progressCallback.onProgress((idx + 1).toLong(), totalPages.toLong())
        }

        // Write pages.json only after all pages succeed so partial downloads can be resumed cleanly
        manifestFile.writeText(ComicManifestParser.encodeManifest(manifest))
        totalBytes += manifestFile.length()

        downloadDao.updateFile(
            manifestEntity.copy(
                size = totalBytes,
                status = DownloadStatus.DOWNLOADED,
            ),
        )
    }

    private fun downloadPageWithRetry(url: String, authHeader: String, target: File) {
        var lastError: Exception? = null
        val tempFile = File(target.parentFile, "${target.name}.tmp")
        repeat(MAX_PAGE_RETRIES) { attempt ->
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", authHeader)
                    .build()
                okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code} downloading comic page $url")
                    }
                    val body = response.body ?: throw IOException("Empty body downloading comic page $url")
                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                }
                if (tempFile.length() == 0L) {
                    throw IOException("Zero-byte comic page from $url")
                }
                if (target.exists()) target.delete()
                if (!tempFile.renameTo(target)) {
                    tempFile.copyTo(target, overwrite = true)
                    tempFile.delete()
                }
                return
            } catch (e: IOException) {
                lastError = e
                tempFile.delete()
                Timber.w(e, "Retrying comic page %s (attempt %d/%d)", url, attempt + 1, MAX_PAGE_RETRIES)
            }
        }
        throw lastError ?: IOException("Failed to download comic page $url")
    }

    private suspend fun downloadCoverIfAvailable(api: ApiClient, downloadWithFiles: DownloadFiles) {
        val item = downloadWithFiles.download.item
        val imageTag = item.imageTags?.get(ImageType.PRIMARY) ?: return
        val coverFile = storage.getPrimaryImageFile(item.id)
        val entity = upsertFileEntity(
            existing = downloadWithFiles.files.firstOrNull { it.type == DownloadFileType.IMAGE_PRIMARY },
            downloadId = downloadWithFiles.download.id,
            type = DownloadFileType.IMAGE_PRIMARY,
            file = coverFile,
        )

        if (coverFile.exists() && coverFile.length() > 0L) {
            downloadDao.updateFile(entity.copy(size = coverFile.length(), status = DownloadStatus.DOWNLOADED))
            return
        }

        val url = api.imageApi.getItemImageUrl(
            itemId = item.id,
            imageType = ImageType.PRIMARY,
            tag = imageTag,
            format = ImageFormat.WEBP,
        )
        runCatching {
            val request = Request.Builder()
                .url(url)
                .header("Authorization", buildAuthHeader(api))
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use
                response.body?.byteStream()?.use { input ->
                    FileOutputStream(coverFile).use { output -> input.copyTo(output) }
                }
            }
            if (coverFile.length() > 0L) {
                downloadDao.updateFile(entity.copy(size = coverFile.length(), status = DownloadStatus.DOWNLOADED))
            }
        }.onFailure { Timber.w(it, "Could not cache cover for %s", item.id) }
    }

    private fun fetchComicPages(api: ApiClient, itemId: String): RemoteBookPagesPayload? {
        val baseUrl = api.baseUrl?.trimEnd('/') ?: return null
        val body = executeAuthorizedGetString(api, "$baseUrl/Books/$itemId/Pages") ?: return null
        return ComicManifestParser.parsePagesResponse(body, itemId)
    }

    private fun executeAuthorizedGetString(api: ApiClient, url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", buildAuthHeader(api))
            .build()
        return runCatching {
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.string()
            }
        }.getOrNull()
    }

    private fun buildAuthHeader(api: ApiClient): String = AuthorizationHeaderBuilder.buildHeader(
        clientName = api.clientInfo.name,
        clientVersion = api.clientInfo.version,
        deviceId = api.deviceInfo.id,
        deviceName = api.deviceInfo.name,
        accessToken = api.accessToken,
    )

    private suspend fun upsertFileEntity(
        existing: DownloadFileEntity?,
        downloadId: Long,
        type: DownloadFileType,
        file: File,
    ): DownloadFileEntity {
        val uri = Uri.fromFile(file)
        if (existing != null) {
            val updated = existing.copy(
                type = type,
                fileName = file.name,
                uri = uri,
                status = DownloadStatus.QUEUED,
            )
            downloadDao.updateFile(updated)
            return updated
        }
        val created = DownloadFileEntity(
            downloadId = downloadId,
            type = type,
            size = 0L,
            fileName = file.name,
            uri = uri,
            status = DownloadStatus.QUEUED,
        )
        val id = downloadDao.insertFile(created)
        return created.copy(id = id)
    }

    companion object {
        private const val MAX_PAGE_RETRIES = 3
    }
}
