package org.jellyfin.mobile.offline

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.data.dao.OfflineReadingProgressDao
import org.jellyfin.mobile.data.entity.OfflineReadingProgressEntity
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import timber.log.Timber
import java.util.UUID

/**
 * Pure helper for determining completion state and sync timestamps.
 */
object OfflineProgressPolicy {
    fun shouldMarkCompleted(pageIndex: Int, pageCount: Int, explicitCompleted: Boolean): Boolean {
        if (explicitCompleted) return true
        return pageCount > 0 && pageIndex >= pageCount - 1
    }

    fun shouldOverwrite(existingUpdatedAt: Long?, incomingUpdatedAt: Long): Boolean =
        existingUpdatedAt == null || incomingUpdatedAt >= existingUpdatedAt
}

/**
 * Persists offline reading progress to Room and syncs pending entries back to Jellyfin when online.
 */
class OfflineProgressSyncManager(
    private val progressDao: OfflineReadingProgressDao,
    private val apiClientController: ApiClientController,
    private val okHttpClient: OkHttpClient,
) {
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
        )
        progressDao.upsert(entity)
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

        val percent = if (entry.pageCount > 0) {
            ((entry.pageIndex + 1).toDouble() / entry.pageCount.toDouble()).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val ticks = (percent * 10_000_000L * 100L).toLong()

        val payload = """{"Played":${entry.isCompleted},"PlaybackPositionTicks":$ticks}"""
        val userDataUrl = "$baseUrl/UserItems/${entry.itemId}/UserData"
        val request = Request.Builder()
            .url(userDataUrl)
            .header("Authorization", authHeader)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            if (response.isSuccessful) return true
        }

        // Fallback to standard PlayedItems endpoint if completed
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
