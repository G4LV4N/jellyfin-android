package org.jellyfin.mobile.offline

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.documentfile.provider.DocumentFile
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jellyfin.mobile.app.StorageManager
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.dao.OfflineHomeSnapshotDao
import org.jellyfin.mobile.data.dao.OfflineMetadataDao
import org.jellyfin.mobile.data.dao.OfflineReadingProgressDao
import org.jellyfin.mobile.webapp.WebappFunctionChannel
import org.jellyfin.mobile.downloads.DownloadFileType
import org.jellyfin.mobile.downloads.DownloadManager
import org.jellyfin.mobile.downloads.DownloadsViewModel
import org.jellyfin.mobile.utils.BackPressInterceptor
import org.koin.android.ext.android.inject
import java.io.File
import java.io.FileInputStream
import java.util.UUID

/**
 * Full Jellyfin-style Offline Mode UI served locally via `WebViewAssetLoader`.
 * Reuses `DownloadsViewModel.openDownload()` so Video opens in `PlayerFragment` (ExoPlayer),
 * EPUB/PDF/Comics/Manga open in `OfflineReaderFragment` (bundled BookOsd), and Audio plays
 * inline via the HTML5 audio mini-player with zero internet required.
 */
class OfflineModeFragment : Fragment(), BackPressInterceptor {
    private val downloadDao: DownloadDao by inject()
    private val metadataDao: OfflineMetadataDao by inject()
    private val snapshotDao: OfflineHomeSnapshotDao by inject()
    private val progressDao: OfflineReadingProgressDao by inject()
    private val progressSyncManager: OfflineProgressSyncManager by inject()
    private val downloadManager: DownloadManager by inject()
    private val storageManager: StorageManager by inject()
    private val offlineBookStorage: OfflineBookStorage by inject()
    private val webappFunctionChannel: WebappFunctionChannel by inject()
    private val downloadsViewModel: DownloadsViewModel by viewModels()

    private var webView: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val appContext = requireContext().applicationContext
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(appContext))
            .addPathHandler(
                "/offline-media/",
                OfflineMediaPathHandler(
                    context = appContext,
                    downloadDao = downloadDao,
                    storageManager = storageManager,
                    internalStorage = offlineBookStorage,
                ),
            )
            .build()

        return WebView(requireContext()).apply {
            webView = this
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(0xFF101010.toInt())

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_NO_CACHE
            }

            webViewClient = object : WebViewClientCompat() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)
            }

            addJavascriptInterface(OfflineModeBridge(), "OfflineModeBridge")
            loadUrl("https://appassets.androidplatform.net/assets/offline_mode/index.html")
        }
    }

    override fun onResume() {
        super.onResume()
        webView?.evaluateJavascript("window.__offlineModeRefresh && window.__offlineModeRefresh();", null)
    }

    override fun onInterceptBackPressed(): Boolean {
        val currentWebView = webView ?: return false
        currentWebView.evaluateJavascript("window.__offlineModeHandleBack ? window.__offlineModeHandleBack() : false") { result ->
            val handled = result?.trim() == "true"
            if (!handled) {
                exitOfflineMode()
            }
        }
        return true
    }

    override fun onDestroyView() {
        webView?.apply {
            removeJavascriptInterface("OfflineModeBridge")
            stopLoading()
            destroy()
        }
        webView = null
        super.onDestroyView()
    }

    private fun exitOfflineMode() {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { progressSyncManager.syncPending() }
        }
        webappFunctionChannel.refreshHome()
        if (isAdded && !parentFragmentManager.isStateSaved) {
            parentFragmentManager.popBackStackImmediate()
        }
    }

    @Suppress("unused")
    private inner class OfflineModeBridge {
        @JavascriptInterface
        fun getLibraryJson(): String = runBlocking(Dispatchers.IO) {
            val allWithFiles = downloadDao.getAllDownloadsWithFiles().first()
            val downloads = allWithFiles.map { it.download }
            val metadataById = metadataDao.getAll().associateBy { it.itemId }
            val progressById = progressDao.observeAll().first().associateBy { it.itemId }

            val sizeByDownloadId = mutableMapOf<Long, Long>()
            val coverUrlByDownloadId = mutableMapOf<Long, String?>()

            for (entry in allWithFiles) {
                val totalFileSize = entry.files.sumOf { it.size.coerceAtLeast(0L) }
                sizeByDownloadId[entry.download.id] = totalFileSize

                val hasCoverFile = entry.files.any { it.type == DownloadFileType.IMAGE_PRIMARY }
                val legacyCover = offlineBookStorage.getPrimaryImageFile(entry.download.itemId).takeIf { it.exists() }
                coverUrlByDownloadId[entry.download.id] = if (hasCoverFile || legacyCover != null) {
                    "https://appassets.androidplatform.net/offline-media/cover/${entry.download.itemId}"
                } else {
                    null
                }
            }

            val homeSnapshot = snapshotDao.getLatest()
            val payload = OfflineLibraryOrganizer.buildPayload(
                downloads = downloads,
                metadataById = metadataById,
                progressById = progressById,
                sizeByDownloadId = sizeByDownloadId,
                coverUrlByDownloadId = coverUrlByDownloadId,
                homeSnapshot = homeSnapshot,
            )
            OfflineLibraryOrganizer.encodePayload(payload)
        }

        @JavascriptInterface
        fun getAudioStreamUrl(itemIdStr: String): String {
            return "https://appassets.androidplatform.net/offline-media/audio/$itemIdStr"
        }

        @JavascriptInterface
        fun openItem(itemIdStr: String) {
            val itemId = runCatching { UUID.fromString(itemIdStr) }.getOrNull() ?: return
            lifecycleScope.launch(Dispatchers.IO) {
                val all = downloadDao.getAllDownloadsWithFiles().first()
                val target = all.firstOrNull { it.download.itemId == itemId }?.download ?: return@launch
                launch(Dispatchers.Main) {
                    downloadsViewModel.openDownload(target)
                }
            }
        }

        @JavascriptInterface
        fun openItemFromBeginning(itemIdStr: String) {
            val itemId = runCatching { UUID.fromString(itemIdStr) }.getOrNull() ?: return
            lifecycleScope.launch(Dispatchers.IO) {
                val all = downloadDao.getAllDownloadsWithFiles().first()
                val target = all.firstOrNull { it.download.itemId == itemId }?.download ?: return@launch
                progressSyncManager.markPlayed(target.itemId, target.serverId, target.userId, target.item.mediaType.name, played = false)
                launch(Dispatchers.Main) {
                    downloadsViewModel.openDownload(target)
                }
            }
        }

        @JavascriptInterface
        fun setItemPlayed(itemIdStr: String, played: Boolean) {
            val itemId = runCatching { UUID.fromString(itemIdStr) }.getOrNull() ?: return
            lifecycleScope.launch(Dispatchers.IO) {
                val target = downloadDao.getDownloadByItemId(itemId) ?: return@launch
                progressSyncManager.markPlayed(target.itemId, target.serverId, target.userId, target.item.mediaType.name, played)
            }
        }

        @JavascriptInterface
        fun setItemsPlayed(itemIdsJson: String, played: Boolean) {
            lifecycleScope.launch(Dispatchers.IO) {
                val ids = runCatching {
                    Json.parseToJsonElement(itemIdsJson).jsonArray.mapNotNull {
                        runCatching { UUID.fromString(it.jsonPrimitive.content) }.getOrNull()
                    }
                }.getOrDefault(emptyList())
                for (id in ids) {
                    val target = downloadDao.getDownloadByItemId(id) ?: continue
                    progressSyncManager.markPlayed(target.itemId, target.serverId, target.userId, target.item.mediaType.name, played)
                }
            }
        }

        @JavascriptInterface
        fun setItemFavorite(itemIdStr: String, isFavorite: Boolean) {
            val itemId = runCatching { UUID.fromString(itemIdStr) }.getOrNull() ?: return
            lifecycleScope.launch(Dispatchers.IO) {
                val target = downloadDao.getDownloadByItemId(itemId) ?: return@launch
                progressSyncManager.setFavorite(target.itemId, target.serverId, target.userId, target.item.mediaType.name, isFavorite)
            }
        }

        @JavascriptInterface
        fun getSyncStatusJson(): String = runBlocking(Dispatchers.IO) {
            val pending = progressSyncManager.getPendingCount()
            buildJsonObject {
                put("pendingCount", pending)
                put("lastSyncedAtUtc", progressSyncManager.lastSyncedAtUtc)
                put("lastError", progressSyncManager.lastSyncError ?: "")
            }.toString()
        }

        @JavascriptInterface
        fun syncNow() {
            lifecycleScope.launch(Dispatchers.IO) {
                val firstDownload = downloadDao.getAllDownloads().first().firstOrNull()
                if (firstDownload != null) {
                    progressSyncManager.syncTwoWay(firstDownload.serverId, firstDownload.userId)
                } else {
                    progressSyncManager.syncPending()
                }
                launch(Dispatchers.Main) {
                    webView?.evaluateJavascript("window.__offlineModeRefresh && window.__offlineModeRefresh();", null)
                }
            }
        }

        @JavascriptInterface
        fun getSyncedSettingsJson(): String = runBlocking(Dispatchers.IO) {
            progressSyncManager.getSyncedSettingsJson()
        }

        @JavascriptInterface
        fun saveSyncedSettings(settingsJson: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                val firstDownload = downloadDao.getAllDownloads().first().firstOrNull() ?: return@launch
                progressSyncManager.saveSyncedSettings(firstDownload.serverId, firstDownload.userId, settingsJson)
            }
        }

        @JavascriptInterface
        fun deleteDownload(downloadId: Long) {
            lifecycleScope.launch(Dispatchers.IO) {
                downloadManager.delete(downloadId, deleteFiles = true)
            }
        }

        @JavascriptInterface
        fun retryDownload(downloadId: Long) {
            lifecycleScope.launch(Dispatchers.IO) {
                val download = downloadDao.getDownload(downloadId) ?: return@launch
                downloadManager.resume(download)
            }
        }

        @JavascriptInterface
        fun clearOfflineLibrary() {
            lifecycleScope.launch(Dispatchers.IO) {
                val all = downloadDao.getAllDownloadsWithFiles().first().map { it.download }
                downloadManager.clearOfflineLibrary(all)
            }
        }

        @JavascriptInterface
        fun exitOfflineMode() {
            lifecycleScope.launch(Dispatchers.Main) {
                this@OfflineModeFragment.exitOfflineMode()
            }
        }
    }

    /**
     * Serves local cached covers and audio streams from SAF or internal storage without
     * exposing raw `file://` access to the WebView.
     */
    private class OfflineMediaPathHandler(
        private val context: Context,
        private val downloadDao: DownloadDao,
        private val storageManager: StorageManager,
        private val internalStorage: OfflineBookStorage,
    ) : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            val segments = path.split('/').filter { it.isNotBlank() }
            if (segments.size < 2) return null

            val kind = segments[0]
            val itemId = runCatching { UUID.fromString(segments[1]) }.getOrNull() ?: return null

            return runCatching {
                when (kind) {
                    "cover" -> openCoverResponse(itemId)
                    "audio" -> openAudioResponse(itemId)
                    else -> null
                }
            }.getOrNull()
        }

        private fun openCoverResponse(itemId: UUID): WebResourceResponse? = runBlocking(Dispatchers.IO) {
            val all = downloadDao.getAllDownloadsWithFiles().first()
            val entry = all.firstOrNull { it.download.itemId == itemId }
            val safCover = entry?.files?.firstOrNull { it.type == DownloadFileType.IMAGE_PRIMARY }
            if (safCover != null && safCover.uri.scheme == "content") {
                val stream = context.contentResolver.openInputStream(safCover.uri)
                if (stream != null) {
                    return@runBlocking WebResourceResponse(guessMime(safCover.fileName), null, stream)
                }
            }
            val legacyFile = internalStorage.getPrimaryImageFile(itemId).takeIf { it.exists() }
            if (legacyFile != null) {
                return@runBlocking WebResourceResponse(guessMime(legacyFile.name), null, FileInputStream(legacyFile))
            }
            null
        }

        private fun openAudioResponse(itemId: UUID): WebResourceResponse? = runBlocking(Dispatchers.IO) {
            val all = downloadDao.getAllDownloadsWithFiles().first()
            val entry = all.firstOrNull { it.download.itemId == itemId } ?: return@runBlocking null
            val mainFile = entry.files.firstOrNull { it.type == DownloadFileType.ITEM } ?: return@runBlocking null
            val uri = mainFile.uri
            val stream = when (uri.scheme) {
                "content" -> context.contentResolver.openInputStream(uri)
                "file" -> uri.path?.let(::File)?.takeIf { it.exists() }?.let(::FileInputStream)
                else -> {
                    val root = storageManager.getStorageLocation()
                    val doc = root?.findFile(entry.download.path)?.findFile(mainFile.fileName)
                    doc?.uri?.let { context.contentResolver.openInputStream(it) }
                }
            } ?: return@runBlocking null

            WebResourceResponse(guessMime(mainFile.fileName), null, stream)
        }

        private fun guessMime(fileName: String): String {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: when (ext) {
                    "webp" -> "image/webp"
                    "jpg", "jpeg" -> "image/jpeg"
                    "png" -> "image/png"
                    "mp3" -> "audio/mpeg"
                    "flac" -> "audio/flac"
                    "m4a", "aac" -> "audio/mp4"
                    "ogg", "opus" -> "audio/ogg"
                    else -> "application/octet-stream"
                }
        }
    }
}
