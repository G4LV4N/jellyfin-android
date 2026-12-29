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
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jellyfin.mobile.app.StorageManager
import org.jellyfin.mobile.utils.BackPressInterceptor
import org.jellyfin.mobile.webapp.WebappFunctionChannel
import org.koin.android.ext.android.inject
import java.io.FileInputStream
import java.util.UUID

/**
 * Self-contained offline reader fragment hosting our bundled BookOsd-style reader
 * (`app/src/main/assets/offline_reader/`) via `WebViewAssetLoader` at
 * `https://appassets.androidplatform.net/` so EPUB, PDF, and pre-extracted comic pages
 * stream safely from either the user's assigned SAF Downloads folder (SD card) or
 * legacy app-private storage without external apps or internet access.
 */
class OfflineReaderFragment : Fragment(), BackPressInterceptor {
    private val offlineStorage: OfflineBookStorage by inject()
    private val storageManager: StorageManager by inject()
    private val progressSyncManager: OfflineProgressSyncManager by inject()
    private val webappFunctionChannel: WebappFunctionChannel by inject()

    private var webView: WebView? = null
    private lateinit var itemId: UUID
    private var serverId: Long = 0L
    private var userId: Long = 0L
    private var title: String = "Offline Book"
    private var seriesName: String = ""
    private var mode: String = "comic"
    private var sourceUrl: String = ""
    private var initialPageIndex: Int = 0
    private var initialEpubCfi: String = ""
    private var folderName: String = ""
    private var contentUriString: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val args = requireArguments()
        itemId = UUID.fromString(requireNotNull(args.getString(ARG_ITEM_ID)))
        serverId = args.getLong(ARG_SERVER_ID)
        userId = args.getLong(ARG_USER_ID)
        title = args.getString(ARG_TITLE).orEmpty().ifEmpty { "Offline Book" }
        seriesName = args.getString(ARG_SERIES_NAME).orEmpty()
        mode = args.getString(ARG_MODE).orEmpty()
        sourceUrl = args.getString(ARG_SOURCE_URL).orEmpty()
        initialPageIndex = args.getInt(ARG_PAGE_INDEX, 0)
        initialEpubCfi = args.getString(ARG_EPUB_CFI).orEmpty()
        folderName = args.getString(ARG_FOLDER_NAME).orEmpty()
        contentUriString = args.getString(ARG_CONTENT_URI).orEmpty()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(requireContext()))
            .addPathHandler(
                "/offline/",
                OfflineFilesPathHandler(
                    context = requireContext().applicationContext,
                    storageManager = storageManager,
                    internalStorage = offlineStorage,
                    targetItemId = itemId,
                    folderName = folderName,
                    directContentUri = contentUriString.takeIf { it.isNotBlank() }?.let(Uri::parse),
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
                cacheMode = WebSettings.LOAD_NO_CACHE
                builtInZoomControls = true
                displayZoomControls = false
            }

            webViewClient = object : WebViewClientCompat() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)
            }

            addJavascriptInterface(OfflineReaderBridge(), "OfflineReaderBridge")
            loadUrl("https://appassets.androidplatform.net/assets/offline_reader/index.html")
        }
    }

    override fun onInterceptBackPressed(): Boolean {
        closeReader()
        return true
    }

    override fun onPause() {
        webView?.evaluateJavascript("window.__offlineReaderFlushProgress && window.__offlineReaderFlushProgress();", null)
        super.onPause()
    }

    override fun onStop() {
        webView?.evaluateJavascript("window.__offlineReaderFlushProgress && window.__offlineReaderFlushProgress();", null)
        super.onStop()
    }

    override fun onDestroyView() {
        webView?.apply {
            removeJavascriptInterface("OfflineReaderBridge")
            stopLoading()
            destroy()
        }
        webView = null
        super.onDestroyView()
    }

    private fun closeReader() {
        webappFunctionChannel.refreshHome()
        if (isAdded && !parentFragmentManager.isStateSaved) {
            parentFragmentManager.popBackStackImmediate()
        }
    }

    inner class OfflineReaderBridge {
        @JavascriptInterface
        fun getReaderConfig(): String = buildJsonObject {
            put("itemId", itemId.toString())
            put("title", title)
            put("seriesName", seriesName)
            put("mode", mode)
            put("sourceUrl", sourceUrl)
            put("pageIndex", initialPageIndex)
            put("epubCfi", initialEpubCfi)
        }.toString()

        @JavascriptInterface
        fun saveProgress(pageIndex: Int, pageCount: Int, epubCfi: String?, isCompleted: Boolean) {
            lifecycleScope.launch {
                progressSyncManager.recordProgress(
                    itemId = itemId,
                    serverId = serverId,
                    userId = userId,
                    pageIndex = pageIndex,
                    pageCount = pageCount,
                    epubCfi = epubCfi?.takeIf { it.isNotBlank() },
                    explicitCompleted = isCompleted,
                )
            }
        }

        @JavascriptInterface
        fun getSyncedReaderPrefs(): String = try {
            kotlinx.coroutines.runBlocking {
                progressSyncManager.getSyncedSettingsJson(serverId, userId)
            }
        } catch (_: Exception) {
            "{}"
        }

        @JavascriptInterface
        fun saveSyncedReaderPrefs(json: String) {
            lifecycleScope.launch {
                progressSyncManager.saveSyncedSettings(serverId, userId, json)
            }
        }

        @JavascriptInterface
        fun closeReader() {
            activity?.runOnUiThread {
                this@OfflineReaderFragment.closeReader()
            }
        }
    }

    /**
     * Streams local files safely from the user's assigned SAF folder (SD card) with an
     * in-memory page index cache for instant comic page turns, and falls back to legacy
     * app-private [OfflineBookStorage] if an older download lives there.
     */
    private class OfflineFilesPathHandler(
        private val context: Context,
        private val storageManager: StorageManager,
        private val internalStorage: OfflineBookStorage,
        private val targetItemId: UUID,
        private val folderName: String,
        private val directContentUri: Uri?,
    ) : WebViewAssetLoader.PathHandler {
        private val safPagesCache: Map<String, DocumentFile> by lazy {
            val pagesDir = resolveSafItemDir()?.findFile(OfflineBookStorage.PAGES_FOLDER_NAME)
                ?.takeIf { it.isDirectory }
                ?: return@lazy emptyMap()
            pagesDir.listFiles()
                .filter { it.isFile && !it.name.isNullOrBlank() }
                .associateBy { it.name!! }
        }

        private val safItemDir: DocumentFile? by lazy { resolveSafItemDir() }

        private fun resolveSafItemDir(): DocumentFile? {
            if (folderName.isBlank()) return null
            val root = storageManager.getStorageLocation() ?: return null
            val safeName = OfflineBookHelper.sanitizeFileName(folderName, targetItemId.toString())
            return root.findFile(folderName)?.takeIf { it.isDirectory }
                ?: root.findFile(safeName)?.takeIf { it.isDirectory }
        }

        override fun handle(path: String): WebResourceResponse? {
            val clean = path.trimStart('/')
            val slash = clean.indexOf('/')
            if (slash <= 0) return null

            val itemIdStr = clean.substring(0, slash)
            val relative = clean.substring(slash + 1)
            val requestedId = runCatching { UUID.fromString(itemIdStr) }.getOrNull() ?: return null
            if (requestedId != targetItemId) return null

            val ext = relative.substringAfterLast('.', "").lowercase()
            val mimeType = when (ext) {
                "json" -> "application/json"
                "pdf" -> "application/pdf"
                "epub" -> "application/epub+zip"
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "webp" -> "image/webp"
                else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: "application/octet-stream"
            }

            // 1. Try direct SAF content URI for root book/manifest file
            val contentUri = directContentUri
            if (!relative.contains('/') && contentUri != null && contentUri.scheme == "content") {
                val doc = DocumentFile.fromSingleUri(context, contentUri)
                if (doc != null && doc.exists()) {
                    val stream = runCatching { context.contentResolver.openInputStream(contentUri) }.getOrNull()
                    if (stream != null) {
                        return WebResourceResponse(
                            mimeType,
                            null,
                            200,
                            "OK",
                            mapOf(
                                "Content-Length" to doc.length().toString(),
                                "Cache-Control" to "no-store",
                            ),
                            stream,
                        )
                    }
                }
            }

            // 2. Try SAF pages/ cache or SAF item folder
            val safDoc = if (relative.startsWith("${OfflineBookStorage.PAGES_FOLDER_NAME}/")) {
                val pageName = relative.removePrefix("${OfflineBookStorage.PAGES_FOLDER_NAME}/")
                safPagesCache[pageName]
            } else {
                safItemDir?.findFile(relative)
            }
            if (safDoc != null && safDoc.exists()) {
                val stream = runCatching { context.contentResolver.openInputStream(safDoc.uri) }.getOrNull()
                if (stream != null) {
                    return WebResourceResponse(
                        mimeType,
                        null,
                        200,
                        "OK",
                        mapOf(
                            "Content-Length" to safDoc.length().toString(),
                            "Cache-Control" to "no-store",
                        ),
                        stream,
                    )
                }
            }

            // 3. Fallback to legacy app-private internal storage
            val internalFile = internalStorage.findLocalFile(requestedId, relative) ?: return null
            return WebResourceResponse(
                mimeType,
                null,
                200,
                "OK",
                mapOf(
                    "Content-Length" to internalFile.length().toString(),
                    "Cache-Control" to "no-store",
                ),
                FileInputStream(internalFile),
            )
        }
    }

    companion object {
        const val ARG_ITEM_ID = "offline_item_id"
        const val ARG_SERVER_ID = "offline_server_id"
        const val ARG_USER_ID = "offline_user_id"
        const val ARG_TITLE = "offline_title"
        const val ARG_SERIES_NAME = "offline_series_name"
        const val ARG_MODE = "offline_mode"
        const val ARG_SOURCE_URL = "offline_source_url"
        const val ARG_PAGE_INDEX = "offline_page_index"
        const val ARG_EPUB_CFI = "offline_epub_cfi"
        const val ARG_FOLDER_NAME = "offline_folder_name"
        const val ARG_CONTENT_URI = "offline_content_uri"
    }
}
