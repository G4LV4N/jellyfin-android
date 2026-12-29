package org.jellyfin.mobile.offline

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.dao.OfflineReadingProgressDao
import org.jellyfin.mobile.data.dao.UserDao
import org.jellyfin.mobile.data.entity.OfflineReadingProgressEntity
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import timber.log.Timber
import java.time.Instant
import java.util.UUID

data class SyncResult(
    val pushedCount: Int,
    val pulledCount: Int,
)

/**
 * Pure helper for completion state, payload tick formatting, and last-write-wins conflict resolution.
 */
object OfflineProgressPolicy {
    const val BOOK_PAGE_TICKS_FACTOR = 10_000L

    fun shouldMarkCompleted(pageIndex: Int, pageCount: Int, explicitCompleted: Boolean): Boolean {
        if (explicitCompleted) return true
        return pageCount > 0 && pageIndex >= pageCount - 1
    }

    fun shouldMarkVideoCompleted(positionTicks: Long, durationTicks: Long, explicitCompleted: Boolean): Boolean {
        if (explicitCompleted) return true
        if (durationTicks <= 0L) return false
        return positionTicks.toDouble() / durationTicks.toDouble() >= 0.90
    }

    fun shouldOverwrite(existingUpdatedAt: Long?, incomingUpdatedAt: Long): Boolean =
        existingUpdatedAt == null || incomingUpdatedAt >= existingUpdatedAt

    /**
     * Last-write-wins conflict rule for pulling server progress into Room:
     * NEVER let an older server timestamp overwrite a newer unsynced local entry.
     */
    fun shouldApplyRemote(local: OfflineReadingProgressEntity?, remoteUpdatedAtUtc: Long): Boolean {
        if (local == null) return true
        if (local.pendingSync && local.updatedAt >= remoteUpdatedAtUtc) return false
        return remoteUpdatedAtUtc > local.updatedAt
    }

    /**
     * Converts a book/comic page index to ticks matching jellyfin-web's comicsPlayer/pdfPlayer
     * convention (`startPositionTicks / 10000`). Advancing past page 1 (pageIndex >= 1) yields > 0 ticks.
     */
    fun computeReportedTicks(entry: OfflineReadingProgressEntity): Long {
        val isMedia = entry.mediaType.equals("Video", ignoreCase = true) ||
            entry.mediaType.equals("Audio", ignoreCase = true)
        if (isMedia) {
            return entry.positionTicks.coerceAtLeast(0L)
        }
        if (entry.isCompleted) {
            return 0L
        }
        return (entry.pageIndex.coerceAtLeast(0) * BOOK_PAGE_TICKS_FACTOR)
    }

    fun buildUserDataPayload(entry: OfflineReadingProgressEntity): String {
        val ticks = computeReportedTicks(entry)
        val lastPlayedIso = Instant.ofEpochMilli(
            (if (entry.lastPlayedUtc > 0L) entry.lastPlayedUtc else entry.updatedAt),
        ).toString()
        return """{"Played":${entry.isCompleted},"PlaybackPositionTicks":$ticks,"LastPlayedDate":"$lastPlayedIso"}"""
    }
}

/**
 * Persists offline reading AND video/audio playback progress to Room and performs durable
 * two-way sync (Offline -> Online push, then Online -> Offline pull with last-write-wins).
 */
class OfflineProgressSyncManager(
    private val progressDao: OfflineReadingProgressDao,
    private val apiClientController: ApiClientController,
    private val okHttpClient: OkHttpClient,
) : KoinComponent {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun recordProgress(
        itemId: UUID,
        serverId: Long,
        userId: Long,
        pageIndex: Int,
        pageCount: Int,
        epubCfi: String? = null,
        explicitCompleted: Boolean = false,
    ): OfflineReadingProgressEntity = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val completed = OfflineProgressPolicy.shouldMarkCompleted(pageIndex, pageCount, explicitCompleted)
        val entity = OfflineReadingProgressEntity(
            itemId = itemId,
            serverId = serverId,
            userId = userId,
            pageIndex = pageIndex.coerceAtLeast(0),
            pageCount = pageCount.coerceAtLeast(0),
            epubCfi = epubCfi,
            isCompleted = completed,
            updatedAt = now,
            pendingSync = true,
            mediaType = "Book",
            positionTicks = pageIndex.coerceAtLeast(0) * OfflineProgressPolicy.BOOK_PAGE_TICKS_FACTOR,
            durationTicks = pageCount.coerceAtLeast(0) * OfflineProgressPolicy.BOOK_PAGE_TICKS_FACTOR,
            lastPlayedUtc = now,
        )
        progressDao.upsert(entity)
        runCatching { OfflineSyncWorker.schedule(get<android.content.Context>()) }
        entity
    }

    suspend fun recordMediaProgress(
        itemId: UUID,
        serverId: Long,
        userId: Long,
        mediaType: String,
        positionTicks: Long,
        durationTicks: Long,
        explicitCompleted: Boolean = false,
        pendingSync: Boolean = true,
    ): OfflineReadingProgressEntity = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val completed = OfflineProgressPolicy.shouldMarkVideoCompleted(positionTicks, durationTicks, explicitCompleted)
        val entity = OfflineReadingProgressEntity(
            itemId = itemId,
            serverId = serverId,
            userId = userId,
            pageIndex = 0,
            pageCount = 0,
            epubCfi = null,
            isCompleted = completed,
            updatedAt = now,
            pendingSync = pendingSync,
            mediaType = mediaType,
            positionTicks = if (completed) 0L else positionTicks.coerceAtLeast(0L),
            durationTicks = durationTicks.coerceAtLeast(0L),
            lastPlayedUtc = now,
        )
        progressDao.upsert(entity)
        if (pendingSync) {
            runCatching { OfflineSyncWorker.schedule(get<android.content.Context>()) }
        }
        entity
    }

    suspend fun getProgress(itemId: UUID): OfflineReadingProgressEntity? = withContext(Dispatchers.IO) {
        progressDao.getByItemId(itemId)
    }

    suspend fun syncPending(): Int = withContext(Dispatchers.IO) {
        val pending = progressDao.getPendingSync()
        if (pending.isEmpty()) return@withContext 0

        var syncedCount = 0
        for (entry in pending) {
            val success = runCatching { pushEntry(entry) }
                .onFailure { Timber.w(it, "Deferred offline progress sync for %s", entry.itemId) }
                .getOrDefault(false)

            if (success) {
                progressDao.markSynced(entry.itemId, entry.updatedAt)
                syncedCount++
            }
        }
        syncedCount
    }

    /**
     * Full two-way sync: ALWAYS pushes newer pending offline progress first, then pulls
     * current server UserData for downloaded items using last-write-wins by UTC timestamp.
     */
    suspend fun syncTwoWay(serverId: Long, userId: Long): SyncResult = withContext(Dispatchers.IO) {
        val pushed = syncPending()
        val pulled = runCatching { pullServerProgress(serverId, userId) }
            .onFailure { Timber.w(it, "Failed to pull server progress") }
            .getOrDefault(0)
        SyncResult(pushedCount = pushed, pulledCount = pulled)
    }

    private suspend fun pullServerProgress(serverId: Long, userId: Long): Int {
        val downloadDao: DownloadDao = get()
        val downloadedItems = downloadDao.getAllDownloads().first().filter { it.serverId == serverId }
        if (downloadedItems.isEmpty()) return 0

        val api = runCatching { apiClientController.getApiClient(serverId, userId) }.getOrNull() ?: return 0
        val baseUrl = api.baseUrl?.trimEnd('/') ?: return 0
        val userGuid = get<UserDao>().getUser(userId)?.userId ?: return 0
        val token = api.accessToken ?: return 0
        val authHeader = AuthorizationHeaderBuilder.buildHeader(
            clientName = api.clientInfo.name,
            clientVersion = api.clientInfo.version,
            deviceId = api.deviceInfo.id,
            deviceName = api.deviceInfo.name,
            accessToken = token,
        )

        var updatedCount = 0
        for (chunk in downloadedItems.chunked(25)) {
            val idsParam = chunk.joinToString(",") { it.itemId.toString() }
            val request = Request.Builder()
                .url("$baseUrl/Users/$userGuid/Items?Ids=$idsParam&Fields=Overview")
                .header("Authorization", authHeader)
                .get()
                .build()

            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use
                val body = response.body?.string().orEmpty()
                val items = runCatching {
                    json.parseToJsonElement(body).jsonObject["Items"]?.jsonArray
                }.getOrNull() ?: return@use

                for (el in items) {
                    val obj = el.jsonObject
                    val idStr = obj["Id"]?.jsonPrimitive?.contentOrNull ?: continue
                    val itemId = runCatching { UUID.fromString(idStr) }.getOrNull() ?: continue
                    val userData = obj["UserData"]?.jsonObject ?: continue

                    val played = userData["Played"]?.jsonPrimitive?.booleanOrNull ?: false
                    val ticks = userData["PlaybackPositionTicks"]?.jsonPrimitive?.longOrNull ?: 0L
                    val lastPlayedStr = userData["LastPlayedDate"]?.jsonPrimitive?.contentOrNull
                    val remoteUtc = lastPlayedStr?.let {
                        runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
                    } ?: 0L

                    val local = progressDao.getByItemId(itemId)
                    if (!OfflineProgressPolicy.shouldApplyRemote(local, remoteUtc)) continue

                    val itemMediaType = obj["MediaType"]?.jsonPrimitive?.contentOrNull ?: "Book"
                    val isBook = itemMediaType.equals("Book", ignoreCase = true)
                    val remotePage = if (isBook) (ticks / OfflineProgressPolicy.BOOK_PAGE_TICKS_FACTOR).toInt() else 0

                    progressDao.upsert(
                        OfflineReadingProgressEntity(
                            itemId = itemId,
                            serverId = serverId,
                            userId = userId,
                            pageIndex = remotePage,
                            pageCount = local?.pageCount ?: 0,
                            epubCfi = local?.epubCfi,
                            isCompleted = played,
                            updatedAt = remoteUtc,
                            pendingSync = false,
                            mediaType = itemMediaType,
                            positionTicks = ticks,
                            durationTicks = local?.durationTicks ?: 0L,
                            lastPlayedUtc = remoteUtc,
                        ),
                    )
                    updatedCount++
                }
            }
        }
        return updatedCount
    }

    private fun pushEntry(entry: OfflineReadingProgressEntity): Boolean {
        val api = apiClientController.getApiClient(entry.serverId, entry.userId)
        val baseUrl = api.baseUrl?.trimEnd('/') ?: return false
        val token = api.accessToken ?: return false
        val authHeader = AuthorizationHeaderBuilder.buildHeader(
            clientName = api.clientInfo.name,
            clientVersion = api.clientInfo.version,
            deviceId = api.deviceInfo.id,
            deviceName = api.deviceInfo.name,
            accessToken = token,
        )

        val payload = OfflineProgressPolicy.buildUserDataPayload(entry)
        val userDataUrl = "$baseUrl/UserItems/${entry.itemId}/UserData"
        val request = Request.Builder()
            .url(userDataUrl)
            .header("Authorization", authHeader)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            if (response.isSuccessful) return true
        }

        if (entry.isCompleted) {
            val playedUrl = "$baseUrl/UserPlayedItems/${entry.itemId}"
            val playedRequest = Request.Builder()
                .url(playedUrl)
                .header("Authorization", authHeader)
                .post("".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            okHttpClient.newCall(playedRequest).execute().use { response ->
                return response.isSuccessful
            }
        }

        return false
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
