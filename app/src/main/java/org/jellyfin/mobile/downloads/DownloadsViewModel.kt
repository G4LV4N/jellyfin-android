package org.jellyfin.mobile.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.app.StorageManager
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.dao.OfflineReadingProgressDao
import org.jellyfin.mobile.data.entity.DownloadEntity
import org.jellyfin.mobile.data.entity.DownloadFiles
import org.jellyfin.mobile.data.entity.OfflineReadingProgressEntity
import org.jellyfin.mobile.events.ActivityEvent
import org.jellyfin.mobile.events.ActivityEventHandler
import org.jellyfin.mobile.offline.OfflineBookHelper
import org.jellyfin.mobile.offline.OfflineBookStorage
import org.jellyfin.mobile.offline.OfflineProgressSyncManager
import org.jellyfin.mobile.player.interaction.PlayOptions
import org.jellyfin.sdk.model.api.MediaType
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.UUID

class DownloadsViewModel : ViewModel(), KoinComponent {

    private val downloadDao: DownloadDao by inject()
    private val progressDao: OfflineReadingProgressDao by inject()
    private val downloadManager: DownloadManager by inject()
    private val activityEventHandler: ActivityEventHandler by inject()
    private val storageManager: StorageManager by inject()
    private val offlineBookStorage: OfflineBookStorage by inject()
    private val progressSyncManager: OfflineProgressSyncManager by inject()

    val downloads: StateFlow<List<DownloadFiles>> = downloadDao
        .getAllDownloadsWithFiles()
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())

    val progressByItemId: StateFlow<Map<UUID, OfflineReadingProgressEntity>> = progressDao
        .observeAll()
        .map { list -> list.associateBy { it.itemId } }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyMap())

    val pendingSyncCount: StateFlow<Int> = progressByItemId
        .map { map -> map.values.count { it.pendingSync } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), 0)

    private val _storageLocation = MutableStateFlow(storageManager.getStorageLocation())
    val storageLocation = _storageLocation.asStateFlow()

    private val _storageLocationAccessible = MutableStateFlow(storageManager.isStorageLocationAccessible())
    val storageLocationAccessible = _storageLocationAccessible.asStateFlow()

    private val _offlineStorageBytes = MutableStateFlow(0L)
    val offlineStorageBytes = _offlineStorageBytes.asStateFlow()

    init {
        refreshOfflineStorageSize()
        syncPendingProgress()
    }

    fun openDownload(download: DownloadEntity) {
        if (OfflineBookHelper.isOfflineBookItem(download.item)) {
            openOfflineBook(download)
            return
        }

        when (download.item.mediaType) {
            MediaType.VIDEO -> {
                val playOptions = PlayOptions(
                    ids = listOf(download.itemId),
                    mediaSourceId = download.itemId.toString(),
                    startIndex = 0,
                    startPosition = null,
                    audioStreamIndex = null,
                    subtitleStreamIndex = null,
                    playFromDownloads = true,
                )
                activityEventHandler.emit(ActivityEvent.LaunchNativePlayer(playOptions))
            }

            MediaType.AUDIO,
            MediaType.PHOTO,
            MediaType.BOOK,
            MediaType.UNKNOWN -> {
                openExternalDownload(download)
            }
        }
    }

    private fun openOfflineBook(download: DownloadEntity) {
        viewModelScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                val files = downloadDao.getFiles(download.id)
                val itemFile = files.firstOrNull { it.type == DownloadFileType.ITEM }

                // 1. Prefer SAF (SD card / assigned downloads folder) item record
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

                // 2. Fallback to legacy app-private internal storage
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

                val savedProgress = progressSyncManager.getProgress(download.itemId)
                Pair(finalResolved, savedProgress)
            }

            if (resolved != null) {
                val (fileInfo, savedProgress) = resolved
                val (mode, sourceUrl, contentUri) = fileInfo
                val seriesName = OfflineBookHelper.resolveSeriesGroup(download.item).takeIf { it != "Standalone" }.orEmpty()
                activityEventHandler.emit(
                    ActivityEvent.OpenOfflineReader(
                        itemId = download.itemId,
                        serverId = download.serverId,
                        userId = download.userId,
                        title = download.item.name ?: download.itemId.toString(),
                        seriesName = seriesName,
                        mode = mode,
                        sourceUrl = sourceUrl,
                        pageIndex = savedProgress?.pageIndex ?: 0,
                        epubCfi = savedProgress?.epubCfi.orEmpty(),
                        folderName = download.path,
                        contentUri = contentUri,
                    ),
                )
            } else {
                // Clean fallback for raw archives downloaded from older servers without /Books/{id}/Pages
                openExternalDownload(download)
            }
        }
    }

    private fun openExternalDownload(download: DownloadEntity) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val storageLocation = storageManager.getStorageLocation()
                val itemLocation = storageLocation?.findFile(download.path)
                if (itemLocation != null && itemLocation.isDirectory) {
                    val filename = download.item.path?.replace(Regex("^.*[\\\\/]"), "")
                    if (filename != null) itemLocation.findFile(filename)?.uri else null
                } else {
                    null
                }
            }?.let {
                activityEventHandler.emit(ActivityEvent.OpenUrl(it.toString(), true))
            }
        }
    }

    fun download(download: DownloadEntity) {
        viewModelScope.launch {
            downloadManager.resume(download)
        }
    }

    fun removeDownload(download: DownloadEntity, deleteFiles: Boolean) {
        viewModelScope.launch {
            downloadManager.delete(download.id, deleteFiles)
            refreshOfflineStorageSize()
        }
    }

    fun removeSeries(seriesName: String) {
        viewModelScope.launch {
            val matching = downloads.value
                .map { it.download }
                .filter {
                    OfflineBookHelper.isOfflineBookItem(it.item) &&
                        OfflineBookHelper.resolveSeriesGroup(it.item).equals(seriesName, ignoreCase = true)
                }
            matching.forEach { downloadManager.delete(it.id, deleteFiles = true) }
            refreshOfflineStorageSize()
        }
    }

    fun clearOfflineLibrary() {
        viewModelScope.launch {
            val allBooks = downloads.value
                .map { it.download }
                .filter { OfflineBookHelper.isOfflineBookItem(it.item) }
            downloadManager.clearOfflineLibrary(allBooks)
            progressDao.deleteAll()
            refreshOfflineStorageSize()
        }
    }

    fun syncPendingProgress() {
        viewModelScope.launch {
            progressSyncManager.syncPending()
        }
    }

    fun refreshOfflineStorageSize() {
        viewModelScope.launch {
            _offlineStorageBytes.value = withContext(Dispatchers.IO) {
                val internalBytes = offlineBookStorage.totalSizeBytes()
                val safBytes = downloads.value
                    .filter { OfflineBookHelper.isOfflineBookItem(it.download.item) }
                    .flatMap { it.files }
                    .filter { it.uri.scheme == "content" }
                    .sumOf { it.size }
                internalBytes + safBytes
            }
        }
    }

    fun changeStorageLocation(uri: android.net.Uri) {
        storageManager.changeStorageLocation(uri)
        _storageLocation.value = storageManager.getStorageLocation()
        _storageLocationAccessible.value = storageManager.isStorageLocationAccessible()
    }
}
