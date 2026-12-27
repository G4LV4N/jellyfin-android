package org.jellyfin.mobile.offline

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jellyfin.mobile.app.StorageManager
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
import java.io.IOException
import java.net.URLEncoder
import kotlin.coroutines.coroutineContext

/**
 * Handles offline downloads for books, PDFs, and comics/manga inside the user's assigned
 * Downloads folder (Storage Access Framework / SD card) with `.nomedia` markers so comic
 * page images stay hidden from the phone's Photos/Gallery app.
 *
 * - Comics/Manga (`cbz`, `cbr`, `cb7`, `cbt`): fetches `pages.json` + pre-extracted JPEG pages
 *   from Jellyfin's `/Books/{itemId}/Pages` API (listing existing files once so resume/retry
 *   is fast on SD cards). Falls back cleanly to raw archive download if a server lacks those routes.
 * - EPUB / PDF: downloads the raw file with HTTP `Range` resume via [FileDownloader].
 */
class OfflineBookDownloader(
    private val context: Context,
    private val storageManager: StorageManager,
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

        val rootDir = storageManager.getStorageLocation()
            ?: error("Downloads folder is not configured. Please choose a downloads folder in Settings.")
        storageManager.ensureNoMedia(rootDir)

        val folderName = OfflineBookHelper.sanitizeFileName(downloadWithFiles.download.path, itemId.toString())
        val itemDir = rootDir.findFile(folderName)?.takeIf { it.isDirectory }
            ?: rootDir.createDirectory(folderName)
            ?: error("Unable to create folder $folderName inside your downloads location.")
        storageManager.ensureNoMedia(itemDir)

        // 1. Download primary cover image if available
        downloadCoverIfAvailable(api, downloadWithFiles, itemDir)

        // 2. For comic archives, prefer pre-extracted pages.json + page images
        val format = OfflineBookHelper.classifyFormat(item)
        if (format == OfflineBookFormat.COMIC_ARCHIVE) {
            val pagesResult = fetchComicPages(api, itemId.toString())
            if (pagesResult != null) {
                downloadComicPages(api, downloadWithFiles, itemDir, pagesResult, progressCallback)
                return@withContext
            }
            Timber.i("Server lacks /Books/%s/Pages; falling back to raw archive download", itemId)
        }

        // 3. Raw file download (EPUB, PDF, or fallback archive) with HTTP Range resume
        val fallbackName = "book.${OfflineBookHelper.extractExtension(item.path) ?: "bin"}"
        val fileName = OfflineBookHelper.sanitizeFileName(item.path.orEmpty(), fallbackName)
        val mimeType = when (OfflineBookHelper.extractExtension(fileName)) {
            "epub" -> "application/epub+zip"
            "pdf" -> "application/pdf"
            "cbz" -> "application/vnd.comicbook+zip"
            "cbr" -> "application/vnd.comicbook-rar"
            else -> "application/octet-stream"
        }
        val targetDoc = itemDir.findFile(fileName)
            ?: itemDir.createFile(mimeType, fileName)
            ?: error("Unable to create file $fileName in $folderName")

        val fileEntity = upsertFileEntity(
            existing = downloadWithFiles.files.firstOrNull { it.type == DownloadFileType.ITEM },
            downloadId = downloadId,
            type = DownloadFileType.ITEM,
            fileName = targetDoc.name ?: fileName,
            uri = targetDoc.uri,
        )

        downloadDao.updateFile(fileEntity.copy(status = DownloadStatus.DOWNLOADING))
        val remoteUri = Uri.parse(api.libraryApi.getDownloadUrl(itemId))

        try {
            val pfd = context.contentResolver.openFileDescriptor(targetDoc.uri, "rw")
                ?: error("Unable to open file descriptor for ${targetDoc.name}")
            fileDownloader.downloadAndSave(
                api = api,
                from = remoteUri,
                to = pfd,
                progressCallback = progressCallback,
            )
            val finalSize = DocumentFile.fromSingleUri(context, targetDoc.uri)?.length() ?: 0L
            downloadDao.updateFile(
                fileEntity.copy(
                    size = finalSize,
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
        itemDir: DocumentFile,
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

        val manifestDoc = itemDir.findFile(OfflineBookStorage.MANIFEST_FILE_NAME)
            ?: itemDir.createFile("application/json", OfflineBookStorage.MANIFEST_FILE_NAME)
            ?: error("Unable to create ${OfflineBookStorage.MANIFEST_FILE_NAME}")

        val manifestEntity = upsertFileEntity(
            existing = downloadWithFiles.files.firstOrNull { it.type == DownloadFileType.ITEM },
            downloadId = downloadId,
            type = DownloadFileType.ITEM,
            fileName = manifestDoc.name ?: OfflineBookStorage.MANIFEST_FILE_NAME,
            uri = manifestDoc.uri,
        )
        downloadDao.updateFile(manifestEntity.copy(status = DownloadStatus.DOWNLOADING))

        val pagesDir = itemDir.findFile(OfflineBookStorage.PAGES_FOLDER_NAME)?.takeIf { it.isDirectory }
            ?: itemDir.createDirectory(OfflineBookStorage.PAGES_FOLDER_NAME)
            ?: error("Unable to create ${OfflineBookStorage.PAGES_FOLDER_NAME} folder")
        storageManager.ensureNoMedia(pagesDir)

        // List existing pages once so resume checks are O(1) instead of O(N) on SD card SAF
        val existingPages = pagesDir.listFiles()
            .filter { it.isFile && !it.name.isNullOrBlank() }
            .associateBy { it.name!! }
            .toMutableMap()

        val totalPages = payload.pages.size.coerceAtLeast(1)
        var totalBytes = 0L

        for ((idx, page) in payload.pages.withIndex()) {
            coroutineContext.ensureActive()
            val existingPage = existingPages[page.localFile]
            val pageSize = if (existingPage != null && existingPage.length() > 0L) {
                existingPage.length()
            } else {
                val targetDoc = existingPage
                    ?: pagesDir.createFile("image/jpeg", page.localFile)
                    ?: error("Unable to create comic page ${page.localFile}")
                existingPages[page.localFile] = targetDoc
                downloadPageWithRetry(
                    url = "$baseUrl/Books/$itemId/Pages/${page.index}?format=jpg",
                    authHeader = authHeader,
                    targetUri = targetDoc.uri,
                )
            }
            totalBytes += pageSize
            progressCallback.onProgress((idx + 1).toLong(), totalPages.toLong())
        }

        // Write pages.json only after all pages succeed so partial downloads can be resumed cleanly
        val manifestBytes = ComicManifestParser.encodeManifest(manifest).toByteArray(Charsets.UTF_8)
        context.contentResolver.openOutputStream(manifestDoc.uri, "wt")?.use { out ->
            out.write(manifestBytes)
        } ?: error("Unable to write ${OfflineBookStorage.MANIFEST_FILE_NAME}")
        totalBytes += manifestBytes.size.toLong()

        downloadDao.updateFile(
            manifestEntity.copy(
                size = totalBytes,
                status = DownloadStatus.DOWNLOADED,
            ),
        )
    }

    private suspend fun downloadPageWithRetry(url: String, authHeader: String, targetUri: Uri): Long {
        var lastError: Exception? = null
        repeat(MAX_PAGE_RETRIES) { attempt ->
            coroutineContext.ensureActive()
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", authHeader)
                    .build()
                var bytesWritten = 0L
                okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code} downloading comic page $url")
                    }
                    val body = response.body ?: throw IOException("Empty body downloading comic page $url")
                    context.contentResolver.openOutputStream(targetUri, "wt")?.use { output ->
                        bytesWritten = body.byteStream().copyTo(output)
                    } ?: throw IOException("Unable to open output stream for $targetUri")
                }
                if (bytesWritten == 0L) {
                    throw IOException("Zero-byte comic page from $url")
                }
                return bytesWritten
            } catch (e: IOException) {
                lastError = e
                Timber.w(e, "Retrying comic page %s (attempt %d/%d)", url, attempt + 1, MAX_PAGE_RETRIES)
                if (attempt + 1 < MAX_PAGE_RETRIES) {
                    delay(PAGE_RETRY_BACKOFF_MS * (attempt + 1))
                }
            }
        }
        throw lastError ?: IOException("Failed to download comic page $url")
    }

    private suspend fun downloadCoverIfAvailable(
        api: ApiClient,
        downloadWithFiles: DownloadFiles,
        itemDir: DocumentFile,
    ) {
        val item = downloadWithFiles.download.item
        val imageTag = item.imageTags?.get(ImageType.PRIMARY) ?: return
        val coverDoc = itemDir.findFile(OfflineBookStorage.PRIMARY_IMAGE_FILE_NAME)
            ?: itemDir.createFile("image/webp", OfflineBookStorage.PRIMARY_IMAGE_FILE_NAME)
            ?: return

        val entity = upsertFileEntity(
            existing = downloadWithFiles.files.firstOrNull { it.type == DownloadFileType.IMAGE_PRIMARY },
            downloadId = downloadWithFiles.download.id,
            type = DownloadFileType.IMAGE_PRIMARY,
            fileName = coverDoc.name ?: OfflineBookStorage.PRIMARY_IMAGE_FILE_NAME,
            uri = coverDoc.uri,
        )

        if (coverDoc.length() > 0L) {
            downloadDao.updateFile(entity.copy(size = coverDoc.length(), status = DownloadStatus.DOWNLOADED))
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
            var bytesWritten = 0L
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use
                val body = response.body ?: return@use
                context.contentResolver.openOutputStream(coverDoc.uri, "wt")?.use { output ->
                    bytesWritten = body.byteStream().copyTo(output)
                }
            }
            if (bytesWritten > 0L) {
                downloadDao.updateFile(entity.copy(size = bytesWritten, status = DownloadStatus.DOWNLOADED))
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
        fileName: String,
        uri: Uri,
    ): DownloadFileEntity {
        if (existing != null) {
            val updated = existing.copy(
                type = type,
                fileName = fileName,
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
            fileName = fileName,
            uri = uri,
            status = DownloadStatus.QUEUED,
        )
        val id = downloadDao.insertFile(created)
        return created.copy(id = id)
    }

    companion object {
        private const val MAX_PAGE_RETRIES = 5
        private const val PAGE_RETRY_BACKOFF_MS = 500L
    }
}
