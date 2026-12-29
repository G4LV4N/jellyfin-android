package org.jellyfin.mobile.downloads

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.app.StorageManager
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.dao.OfflineMetadataDao
import org.jellyfin.mobile.data.entity.DownloadEntity
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.data.entity.UserEntity
import org.jellyfin.mobile.offline.OfflineBookDownloader
import org.jellyfin.mobile.offline.OfflineBookHelper
import org.jellyfin.mobile.offline.OfflineBookStorage
import org.jellyfin.mobile.offline.OfflineLibraryOrganizer
import org.jellyfin.mobile.offline.OfflineMetadataBackfillManager
import org.jellyfin.mobile.webapp.WebappFunctionChannel
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.ItemFields
import java.util.UUID

class DownloadManager(
    private val context: Context,
    private val api: ApiClient,
    private val downloadDao: DownloadDao,
    private val appPreferences: AppPreferences,
    private val storageManager: StorageManager,
    private val offlineBookStorage: OfflineBookStorage,
    private val offlineBookDownloader: OfflineBookDownloader,
    private val offlineMetadataDao: OfflineMetadataDao,
) : KoinComponent {
    companion object {
        /**
         * How many items can be processed at once in [enqueueItems]. If more items are enqueued at once they will be
         * split into separate download chunks.
         */
        private const val ITEMS_BATCH = 25
    }

    suspend fun enqueueItems(
        server: ServerEntity,
        user: UserEntity,
        items: Collection<UUID>,
    ) = withContext(Dispatchers.IO) {
        var enqueuedAny = false
        for (itemsChunk in items.distinct().chunked(ITEMS_BATCH)) {
            val existingItems = downloadDao.getDownloadsByItemIds(itemsChunk)
                .filter { it.serverId == server.id }
                .associateBy { it.itemId }

            val missingOrIncomplete = OfflineLibraryOrganizer.filterAlreadyDownloaded(existingItems.values, itemsChunk)
            if (missingOrIncomplete.isEmpty()) {
                continue
            }

            val response by api.itemsApi.getItems(
                ids = missingOrIncomplete,
                fields = setOf(
                    ItemFields.MEDIA_SOURCES,
                    ItemFields.PATH,
                    ItemFields.OVERVIEW,
                    ItemFields.GENRES,
                    ItemFields.PARENT_ID,
                ),
            )

            // Sanity check, this shouldn't happen really
            if (response.items.isEmpty()) {
                continue
            }

            for (item in response.items) {
                var downloadEntity = existingItems[item.id]
                if (downloadEntity != null) {
                    downloadEntity = downloadEntity.copy(
                        item = item,
                        status = DownloadStatus.QUEUED,
                        modifiedAt = System.currentTimeMillis(),
                    )
                    downloadDao.update(downloadEntity)
                } else {
                    downloadEntity = DownloadEntity(
                        serverId = server.id,
                        userId = user.id,
                        itemId = item.id,
                        item = item,
                        path = item.name ?: item.id.toString(),
                    )
                    downloadDao.insert(downloadEntity)
                }

                offlineMetadataDao.upsert(
                    runCatching { get<OfflineMetadataBackfillManager>().backfillSingleItem(api, item, user.id) }
                        .getOrElse { OfflineLibraryOrganizer.fromBaseItemDto(item) },
                )
                enqueuedAny = true
            }
        }

        if (enqueuedAny && !DownloadWorker.isActive(context)) {
            DownloadWorker.start(context, appPreferences)
        }
    }

    suspend fun resume(downloadEntity: DownloadEntity) = withContext(Dispatchers.IO) {
        downloadDao.update(
            downloadEntity.copy(
                status = DownloadStatus.QUEUED,
                modifiedAt = System.currentTimeMillis(),
            ),
        )

        if (!DownloadWorker.isActive(context)) {
            DownloadWorker.start(context, appPreferences)
        }
    }

    suspend fun cancel(id: Long) = withContext(Dispatchers.IO) {
        val download = downloadDao.getDownload(id) ?: return@withContext
        downloadDao.update(download.copy(status = DownloadStatus.CANCELLED))

        if (download.status == DownloadStatus.DOWNLOADING) {
            DownloadWorker.restart(context, appPreferences)
        }
    }

    suspend fun delete(id: Long, deleteFiles: Boolean) = withContext(Dispatchers.IO) {
        val download = downloadDao.getDownload(id) ?: return@withContext

        downloadDao.delete(id)
        offlineMetadataDao.deleteByItemId(download.itemId)

        if (download.status == DownloadStatus.DOWNLOADING) {
            DownloadWorker.restart(context, appPreferences)
        }

        if (deleteFiles) {
            if (OfflineBookHelper.isOfflineBookItem(download.item)) {
                offlineBookStorage.deleteItemFiles(download.itemId)
            }
            val storageLocation = storageManager.getStorageLocation()
            val folderName = OfflineBookHelper.sanitizeFileName(download.path, download.itemId.toString())
            storageLocation?.findFile(download.path)?.delete()
                ?: storageLocation?.findFile(folderName)?.delete()
        }
        runCatching { get<WebappFunctionChannel>().notifyDownloadsChanged() }
    }

    suspend fun enqueueSeries(
        server: ServerEntity,
        user: UserEntity,
        seriesName: String,
        unreadOnly: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        val ids = offlineBookDownloader.fetchSeriesItemIds(api, seriesName, unreadOnly)
            .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
        if (ids.isNotEmpty()) {
            enqueueItems(server, user, ids)
        }
    }

    suspend fun clearOfflineLibrary(downloads: List<DownloadEntity>) = withContext(Dispatchers.IO) {
        for (download in downloads) {
            delete(download.id, deleteFiles = true)
        }
        offlineMetadataDao.clearAll()
        offlineBookStorage.clearAll()
        runCatching { get<WebappFunctionChannel>().notifyDownloadsChanged() }
    }
}
