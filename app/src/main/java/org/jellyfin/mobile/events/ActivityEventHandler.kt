package org.jellyfin.mobile.events

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.MainActivity
import org.jellyfin.mobile.R
import org.jellyfin.mobile.bridge.JavascriptCallback
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.downloads.DownloadFileType
import org.jellyfin.mobile.downloads.DownloadManager
import org.jellyfin.mobile.downloads.DownloadsFragment
import org.jellyfin.mobile.offline.OfflineBookHelper
import org.jellyfin.mobile.offline.OfflineBookStorage
import org.jellyfin.mobile.offline.OfflineModeFragment
import org.jellyfin.mobile.offline.OfflineProgressSyncManager
import org.jellyfin.mobile.offline.OfflineReaderFragment
import org.jellyfin.mobile.player.interaction.PlayOptions
import org.jellyfin.mobile.player.ui.PlayerFragment
import org.jellyfin.mobile.player.ui.PlayerFullscreenHelper
import org.jellyfin.mobile.settings.SettingsFragment
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.utils.extensions.addFragment
import org.jellyfin.mobile.utils.requestDownload
import org.jellyfin.mobile.webapp.WebappFunctionChannel
import org.jellyfin.sdk.model.api.MediaType
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import timber.log.Timber

class ActivityEventHandler(
    private val webappFunctionChannel: WebappFunctionChannel,
) : KoinComponent {
    private val eventsFlow = MutableSharedFlow<ActivityEvent>(
        extraBufferCapacity = 10,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )

    fun MainActivity.subscribe() {
        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.CREATED) {
                eventsFlow.collect { event ->
                    handleEvent(event)
                }
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun MainActivity.handleEvent(event: ActivityEvent) {
        when (event) {
            is ActivityEvent.ChangeFullscreen -> {
                val fullscreenHelper = PlayerFullscreenHelper(window)
                if (event.isFullscreen) {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    fullscreenHelper.enableFullscreen()
                    window.setBackgroundDrawable(null)
                } else {
                    // Reset screen orientation
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    fullscreenHelper.disableFullscreen()
                    // Reset window background color
                    window.setBackgroundDrawableResource(R.color.theme_background)
                }
            }
            is ActivityEvent.LaunchNativePlayer -> {
                val args = Bundle().apply {
                    putParcelable(Constants.EXTRA_MEDIA_PLAY_OPTIONS, event.playOptions)
                    putParcelable(Constants.EXTRA_WEB_PREFERENCES, event.preferences)
                }
                supportFragmentManager.addFragment<PlayerFragment>(args)
            }
            is ActivityEvent.OpenUrl -> {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, event.uri.toUri())
                    if (event.grantReadPermission) intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(intent)
                } catch (e: ActivityNotFoundException) {
                    Timber.e("openIntent: %s", e.message)
                }
            }
            is ActivityEvent.OpenOfflineReader -> {
                val args = Bundle().apply {
                    putString(OfflineReaderFragment.ARG_ITEM_ID, event.itemId.toString())
                    putLong(OfflineReaderFragment.ARG_SERVER_ID, event.serverId)
                    putLong(OfflineReaderFragment.ARG_USER_ID, event.userId)
                    putString(OfflineReaderFragment.ARG_TITLE, event.title)
                    putString(OfflineReaderFragment.ARG_SERIES_NAME, event.seriesName)
                    putString(OfflineReaderFragment.ARG_MODE, event.mode)
                    putString(OfflineReaderFragment.ARG_SOURCE_URL, event.sourceUrl)
                    putInt(OfflineReaderFragment.ARG_PAGE_INDEX, event.pageIndex)
                    putString(OfflineReaderFragment.ARG_EPUB_CFI, event.epubCfi)
                    putString(OfflineReaderFragment.ARG_FOLDER_NAME, event.folderName)
                    putString(OfflineReaderFragment.ARG_CONTENT_URI, event.contentUri)
                }
                supportFragmentManager.addFragment<OfflineReaderFragment>(args)
            }
            is ActivityEvent.DownloadItems -> {
                lifecycleScope.launch {
                    with(event) { requestDownload(itemIds) }
                }
            }
            is ActivityEvent.OpenOfflineItem -> {
                lifecycleScope.launch {
                    val downloadDao: DownloadDao = get()
                    val offlineBookStorage: OfflineBookStorage = get()
                    val progressSyncManager: OfflineProgressSyncManager = get()
                    val download = withContext(Dispatchers.IO) {
                        downloadDao.getDownloadByItemId(event.itemId)
                    } ?: return@launch

                    if (OfflineBookHelper.isOfflineBookItem(download.item)) {
                        val resolved = withContext(Dispatchers.IO) {
                            val files = downloadDao.getFiles(download.id)
                            val itemFile = files.firstOrNull { it.type == DownloadFileType.ITEM }
                            val safResolved = if (itemFile != null && itemFile.uri.scheme == "content") {
                                val fileName = itemFile.fileName
                                val mode = when {
                                    fileName.equals(OfflineBookStorage.MANIFEST_FILE_NAME, ignoreCase = true) -> "comic"
                                    fileName.endsWith(".pdf", ignoreCase = true) -> "pdf"
                                    fileName.endsWith(".epub", ignoreCase = true) -> "epub"
                                    else -> null
                                }
                                mode?.let { Triple(it, "/offline/${download.itemId}/$fileName", itemFile.uri.toString()) }
                            } else {
                                null
                            }
                            val finalResolved = safResolved ?: run {
                                val mode = offlineBookStorage.detectOfflineMode(download.itemId) ?: return@withContext null
                                val sourceUrl = when (mode) {
                                    "comic" -> "/offline/${download.itemId}/${OfflineBookStorage.MANIFEST_FILE_NAME}"
                                    "pdf" -> offlineBookStorage.findBookFileByExtension(download.itemId, "pdf")
                                        ?.let { "/offline/${download.itemId}/${it.name}" }
                                    "epub" -> offlineBookStorage.findBookFileByExtension(download.itemId, "epub")
                                        ?.let { "/offline/${download.itemId}/${it.name}" }
                                    else -> null
                                } ?: return@withContext null
                                Triple(mode, sourceUrl, "")
                            }
                            Pair(finalResolved, progressSyncManager.getProgress(download.itemId))
                        } ?: return@launch

                        val (fileInfo, savedProgress) = resolved
                        val (mode, sourceUrl, contentUri) = fileInfo
                        emit(
                            ActivityEvent.OpenOfflineReader(
                                itemId = download.itemId,
                                serverId = download.serverId,
                                userId = download.userId,
                                title = download.item.name ?: download.itemId.toString(),
                                seriesName = OfflineBookHelper.resolveSeriesGroup(download.item).takeIf { it != "Standalone" }.orEmpty(),
                                mode = mode,
                                sourceUrl = sourceUrl,
                                pageIndex = savedProgress?.pageIndex ?: 0,
                                epubCfi = savedProgress?.epubCfi.orEmpty(),
                                folderName = download.path,
                                contentUri = contentUri,
                            ),
                        )
                    } else if (download.item.mediaType == MediaType.VIDEO) {
                        val playOptions = PlayOptions(
                            ids = listOf(download.itemId),
                            mediaSourceId = download.itemId.toString(),
                            startIndex = 0,
                            startPosition = null,
                            audioStreamIndex = null,
                            subtitleStreamIndex = null,
                            playFromDownloads = true,
                        )
                        emit(ActivityEvent.LaunchNativePlayer(playOptions))
                    }
                }
            }
            is ActivityEvent.DeleteOfflineItem -> {
                lifecycleScope.launch(Dispatchers.IO) {
                    val downloadDao: DownloadDao = get()
                    val downloadManager: DownloadManager = get()
                    val download = downloadDao.getDownloadByItemId(event.itemId) ?: return@launch
                    downloadManager.delete(download.id, deleteFiles = true)
                    webappFunctionChannel.notifyDownloadsChanged()
                }
            }
            ActivityEvent.OpenDownloads -> {
                supportFragmentManager.addFragment<OfflineModeFragment>()
            }
            is ActivityEvent.CastMessage -> {
                val action = event.action
                chromecast.execute(
                    action,
                    event.args,
                    object : JavascriptCallback() {
                        override fun callback(keep: Boolean, err: String?, result: String?) {
                            webappFunctionChannel.call(
                                """window.NativeShell.castCallback("$action", $keep, $err, $result);""",
                            )
                        }
                    },
                )
            }
            ActivityEvent.RequestBluetoothPermission -> {
                lifecycleScope.launch {
                    bluetoothPermissionHelper.requestBluetoothPermissionIfNecessary()
                }
            }
            ActivityEvent.OpenSettings -> {
                supportFragmentManager.addFragment<SettingsFragment>()
            }
            ActivityEvent.SelectServer -> {
                mainViewModel.resetServer()
            }
            ActivityEvent.ExitApp -> {
                if (serviceBinder?.isPlaying == true) {
                    moveTaskToBack(false)
                } else {
                    finish()
                }
            }
        }
    }

    fun emit(event: ActivityEvent) {
        eventsFlow.tryEmit(event)
    }
}
