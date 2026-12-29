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
import org.jellyfin.mobile.data.dao.OfflineMetadataDao
import org.jellyfin.mobile.data.dao.OfflineReadingProgressDao
import org.jellyfin.mobile.data.dao.OfflineSyncedSettingsDao
import org.jellyfin.mobile.data.dao.UserDao
import org.jellyfin.mobile.data.entity.OfflineReadingProgressEntity
import org.jellyfin.mobile.data.entity.OfflineSyncedSettingsEntity
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import timber.log.Timber
import java.time.Instant
import java.util.UUID

data class SyncResult(
    val pushedCount: Int,
    val pulledCount: Int,
    val settingsSynced: Boolean = false,
    val error: String? = null,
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

    fun shouldApplyRemoteSettings(localUpdatedAtUtc: Long, localPending: Boolean, remoteUpdatedAtUtc: Long): Boolean {
        if (remoteUpdatedAtUtc <= 0L) return false
        if (localPending && localUpdatedAtUtc >= remoteUpdatedAtUtc) return false
        return remoteUpdatedAtUtc > localUpdatedAtUtc
    }

    fun computeReportedTicks(entry: OfflineReadingProgressEntity): Long {
        val isMedia = entry.mediaType.equals("Video", ignoreCase = true) ||
            entry.mediaType.equals("Audio", ignoreCase = true)
        if (isMedia) {
            return if (entry.isCompleted) 0L else entry.positionTicks.coerceAtLeast(0L)
        }
        if (entry.isCompleted) {
            return 0L
        }
        return (entry.pageIndex.coerceAtLeast(0) * BOOK_PAGE_TICKS_FACTOR)
    }

    fun buildUserDataPayload(entry: OfflineReadingProgressEntity): String {
        val ticks = computeReportedTicks(entry)
        val lastPlayedIso = Instant.ofEpochMilli(
            if (entry.lastPlayedUtc > 0L) entry.lastPlayedUtc else entry.updatedAt,
        ).toString()
        val favPart = if (entry.isFavorite != null) ""","IsFavorite":${entry.isFavorite}""" else ""
        return """{"Played":${entry.isCompleted},"PlaybackPositionTicks":$ticks,"LastPlayedDate":"$lastPlayedIso"$favPart}"""
    }
}

/**
 * Persists offline reading, video/audio progress, played/read status, Favorite toggles,
 * and portable synced settings to Room, and performs durable two-way sync with Jellyfin 12.4.
 */
class OfflineProgressSyncManager(
    private val progressDao: OfflineReadingProgressDao,
    private val apiClientController: ApiClientController,
    private val okHttpClient: OkHttpClient,
) : KoinComponent {
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    var lastSyncedAtUtc: Long = 0L
        private set

    @Volatile
    var lastSyncError: String? = null
        private set

    suspend fun recordProgress(
        itemId: UUID,
        serverId: Long,
        userId: Long,
        pageIndex: Int,
        pageCount: Int,
        epubCfi: String? = null,
        explicitCompleted: Boolean = false,
    ): OfflineReadingProgressEntity = withContext(Dispatchers.IO) {
        val existing = progressDao.getByItemId(itemId)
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
            positionTicks = if (completed) 0L else pageIndex.coerceAtLeast(0) * OfflineProgressPolicy.BOOK_PAGE_TICKS_FACTOR,
            durationTicks = pageCount.coerceAtLeast(0) * OfflineProgressPolicy.BOOK_PAGE_TICKS_FACTOR,
            lastPlayedUtc = now,
            isFavorite = existing?.isFavorite,
            syncError = null,
        )
        progressDao.upsert(entity)
        runCatching { OfflineSyncWorker.schedule(get<Context>()) }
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
        val existing = progressDao.getByItemId(itemId)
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
            isFavorite = existing?.isFavorite,
            syncError = null,
        )
        progressDao.upsert(entity)
        if (pendingSync) {
            runCatching { OfflineSyncWorker.schedule(get<Context>()) }
        }
        entity
    }

    suspend fun markPlayed(
        itemId: UUID,
        serverId: Long,
        userId: Long,
        mediaType: String,
        played: Boolean,
    ): OfflineReadingProgressEntity = withContext(Dispatchers.IO) {
        val existing = progressDao.getByItemId(itemId)
        val now = System.currentTimeMillis()
        val entity = (existing ?: OfflineReadingProgressEntity(itemId = itemId, serverId = serverId, userId = userId)).copy(
            serverId = serverId,
            userId = userId,
            mediaType = mediaType,
            isCompleted = played,
            pageIndex = 0,
            positionTicks = 0L,
            updatedAt = now,
            lastPlayedUtc = now,
            pendingSync = true,
            syncError = null,
        )
        progressDao.upsert(entity)
        runCatching { OfflineSyncWorker.schedule(get<Context>()) }
        entity
    }

    suspend fun setFavorite(
        itemId: UUID,
        serverId: Long,
        userId: Long,
        mediaType: String,
        isFavorite: Boolean,
    ): OfflineReadingProgressEntity = withContext(Dispatchers.IO) {
        val existing = progressDao.getByItemId(itemId)
        val now = System.currentTimeMillis()
        val entity = (existing ?: OfflineReadingProgressEntity(itemId = itemId, serverId = serverId, userId = userId)).copy(
            serverId = serverId,
            userId = userId,
            mediaType = mediaType,
            isFavorite = isFavorite,
            updatedAt = now,
            pendingSync = true,
            syncError = null,
        )
        progressDao.upsert(entity)

        // Update cached offline metadata immediately so hearts reflect live without waiting.
        runCatching {
            val metadataDao: OfflineMetadataDao = get()
            metadataDao.getByItemId(itemId)?.let { meta ->
                metadataDao.upsert(meta.copy(isFavorite = isFavorite, updatedAt = now))
            }
        }

        runCatching { OfflineSyncWorker.schedule(get<Context>()) }
        entity
    }

    suspend fun saveSyncedSettings(serverId: Long, userId: Long, settingsJson: String) = withContext(Dispatchers.IO) {
        val settingsDao: OfflineSyncedSettingsDao = get()
        val now = System.currentTimeMillis()
        settingsDao.upsert(
            OfflineSyncedSettingsEntity(
                serverUserKey = "$serverId:$userId",
                serverId = serverId,
                userId = userId,
                settingsJson = settingsJson,
                updatedAtUtc = now,
                pendingSync = true,
            ),
        )
        runCatching { OfflineSyncWorker.schedule(get<Context>()) }
    }

    suspend fun getSyncedSettingsJson(serverId: Long? = null, userId: Long? = null): String = withContext(Dispatchers.IO) {
        val settingsDao: OfflineSyncedSettingsDao = get()
        val entity = if (serverId != null && userId != null) {
            settingsDao.get("$serverId:$userId") ?: settingsDao.getLatest()
        } else {
            settingsDao.getLatest()
        }
        entity?.settingsJson ?: "{}"
    }

    suspend fun getProgress(itemId: UUID): OfflineReadingProgressEntity? = withContext(Dispatchers.IO) {
        progressDao.getByItemId(itemId)
    }

    suspend fun getPendingCount(): Int = withContext(Dispatchers.IO) {
        val progressPending = progressDao.getPendingSync().size
        val settingsPending = runCatching { get<OfflineSyncedSettingsDao>().getPendingSync().size }.getOrDefault(0)
        progressPending + settingsPending
    }

    suspend fun syncPending(): Int = withContext(Dispatchers.IO) {
        val pending = progressDao.getPendingSync()
        if (pending.isEmpty()) return@withContext 0

        var syncedCount = 0
        var firstError: String? = null
        for (entry in pending) {
            val (success, errorMsg) = try {
                pushEntry(entry)
            } catch (e: Exception) {
                Timber.w(e, "Deferred offline progress sync for %s", entry.itemId)
                false to (e.message ?: "Network error")
            }

            if (success) {
                progressDao.markSynced(entry.itemId, entry.updatedAt)
                syncedCount++
            } else {
                firstError = firstError ?: errorMsg
                progressDao.upsert(entry.copy(syncError = errorMsg))
            }
        }

        if (syncedCount > 0 && firstError == null) {
            lastSyncedAtUtc = System.currentTimeMillis()
            lastSyncError = null
        } else if (firstError != null) {
            lastSyncError = firstError
        }
        syncedCount
    }

    suspend fun syncSettingsTwoWay(serverId: Long, userId: Long): Boolean = withContext(Dispatchers.IO) {
        val settingsDao: OfflineSyncedSettingsDao = get()
        val api = runCatching { apiClientController.getApiClient(serverId, userId) }.getOrNull() ?: return@withContext false
        val baseUrl = api.baseUrl?.trimEnd('/') ?: return@withContext false
        val userGuid = get<UserDao>().getUser(userId)?.userId ?: return@withContext false
        val authHeader = buildAuthHeader(api) ?: return@withContext false
        val key = "$serverId:$userId"
        val local = settingsDao.get(key)

        // 1. Push newer pending local settings FIRST
        if (local != null && local.pendingSync) {
            val pushed = pushSettings(baseUrl, userGuid, authHeader, local)
            if (pushed) {
                settingsDao.markSynced(key, local.updatedAtUtc)
            } else {
                return@withContext false
            }
        }

        // 2. Pull server settings and merge via UTC last-write-wins
        val remote = pullSettings(baseUrl, userGuid, authHeader) ?: return@withContext false
        val (remoteJson, remoteUtc) = remote
        val refreshedLocal = settingsDao.get(key)
        if (OfflineProgressPolicy.shouldApplyRemoteSettings(
                localUpdatedAtUtc = refreshedLocal?.updatedAtUtc ?: 0L,
                localPending = refreshedLocal?.pendingSync == true,
                remoteUpdatedAtUtc = remoteUtc,
            )
        ) {
            settingsDao.upsert(
                OfflineSyncedSettingsEntity(
                    serverUserKey = key,
                    serverId = serverId,
                    userId = userId,
                    settingsJson = remoteJson,
                    updatedAtUtc = remoteUtc,
                    pendingSync = false,
                ),
            )
        }
        true
    }

    suspend fun syncTwoWay(serverId: Long, userId: Long): SyncResult = withContext(Dispatchers.IO) {
        val pushed = syncPending()
        val pulled = runCatching { pullServerProgress(serverId, userId) }
            .onFailure {
                lastSyncError = it.message ?: "Failed to pull server progress"
                Timber.w(it, "Failed to pull server progress")
            }
            .getOrDefault(0)
        val settingsOk = runCatching { syncSettingsTwoWay(serverId, userId) }.getOrDefault(false)
        if (lastSyncError == null) {
            lastSyncedAtUtc = System.currentTimeMillis()
        }
        SyncResult(pushedCount = pushed, pulledCount = pulled, settingsSynced = settingsOk, error = lastSyncError)
    }

    private suspend fun pullServerProgress(serverId: Long, userId: Long): Int {
        val downloadDao: DownloadDao = get()
        val metadataDao: OfflineMetadataDao = get()
        val downloadedItems = downloadDao.getAllDownloads().first().filter { it.serverId == serverId }
        if (downloadedItems.isEmpty()) return 0

        val api = runCatching { apiClientController.getApiClient(serverId, userId) }.getOrNull() ?: return 0
        val baseUrl = api.baseUrl?.trimEnd('/') ?: return 0
        val userGuid = get<UserDao>().getUser(userId)?.userId ?: return 0
        val authHeader = buildAuthHeader(api) ?: return 0

        var updatedCount = 0
        for (chunk in downloadedItems.chunked(25)) {
            val idsParam = chunk.joinToString(",") { it.itemId.toString() }
            val request = Request.Builder()
                .url("$baseUrl/Users/$userGuid/Items?Ids=$idsParam&Fields=Overview")
                .header("Authorization", authHeader)
                .get()
                .build()

            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 401) lastSyncError = "HTTP 401: Sign in again to sync"
                    return@use
                }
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
                    val isFav = userData["IsFavorite"]?.jsonPrimitive?.booleanOrNull ?: false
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
                            isFavorite = isFav,
                            syncError = null,
                        ),
                    )
                    metadataDao.getByItemId(itemId)?.let { meta ->
                        if (meta.isFavorite != isFav) {
                            metadataDao.upsert(meta.copy(isFavorite = isFav, updatedAt = remoteUtc))
                        }
                    }
                    updatedCount++
                }
            }
        }
        return updatedCount
    }

    private fun pushEntry(entry: OfflineReadingProgressEntity): Pair<Boolean, String?> {
        val api = apiClientController.getApiClient(entry.serverId, entry.userId)
        val baseUrl = api.baseUrl?.trimEnd('/') ?: return false to "Missing server URL"
        val authHeader = buildAuthHeader(api) ?: return false to "Missing sign-in token"

        val payload = OfflineProgressPolicy.buildUserDataPayload(entry)
        val userDataUrl = "$baseUrl/UserItems/${entry.itemId}/UserData"
        val request = Request.Builder()
            .url(userDataUrl)
            .header("Authorization", authHeader)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        var statusCode = 0
        okHttpClient.newCall(request).execute().use { response ->
            statusCode = response.code
            if (response.isSuccessful) return true to null
        }

        val errorLabel = when (statusCode) {
            401, 403 -> "HTTP $statusCode: Sign in again to sync"
            404 -> "HTTP 404: Item not found on server"
            else -> "HTTP $statusCode: Sync failed"
        }
        return false to errorLabel
    }

    private fun pushSettings(
        baseUrl: String,
        userGuid: UUID,
        authHeader: String,
        local: OfflineSyncedSettingsEntity,
    ): Boolean {
        val getReq = Request.Builder()
            .url("$baseUrl/DisplayPreferences/usersettings?userId=$userGuid&client=$SETTINGS_CLIENT")
            .header("Authorization", authHeader)
            .get()
            .build()

        var prefId = userGuid.toString()
        okHttpClient.newCall(getReq).execute().use { resp ->
            if (resp.isSuccessful) {
                val obj = runCatching { json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject }.getOrNull()
                obj?.get("Id")?.jsonPrimitive?.contentOrNull?.let { prefId = it }
            }
        }

        val escapedJson = json.encodeToString(local.settingsJson)
        val body = """{"Id":"$prefId","Client":"$SETTINGS_CLIENT","CustomPrefs":{"myjellyfinSyncSettings":$escapedJson,"myjellyfinSyncUpdatedAt":"${local.updatedAtUtc}"}}"""
        val postReq = Request.Builder()
            .url("$baseUrl/DisplayPreferences/usersettings?userId=$userGuid&client=$SETTINGS_CLIENT")
            .header("Authorization", authHeader)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        okHttpClient.newCall(postReq).execute().use { resp ->
            return resp.isSuccessful
        }
    }

    private fun pullSettings(baseUrl: String, userGuid: UUID, authHeader: String): Pair<String, Long>? {
        val getReq = Request.Builder()
            .url("$baseUrl/DisplayPreferences/usersettings?userId=$userGuid&client=$SETTINGS_CLIENT")
            .header("Authorization", authHeader)
            .get()
            .build()

        okHttpClient.newCall(getReq).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val root = runCatching { json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject }.getOrNull() ?: return null
            val prefs = root["CustomPrefs"]?.jsonObject ?: return null
            val rawSettings = prefs["myjellyfinSyncSettings"]?.jsonPrimitive?.contentOrNull ?: return null
            val updatedAt = prefs["myjellyfinSyncUpdatedAt"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
            return rawSettings to updatedAt
        }
    }

    private fun buildAuthHeader(api: org.jellyfin.sdk.api.client.ApiClient): String? {
        val token = api.accessToken ?: return null
        return AuthorizationHeaderBuilder.buildHeader(
            clientName = api.clientInfo.name,
            clientVersion = api.clientInfo.version,
            deviceId = api.deviceInfo.id,
            deviceName = api.deviceInfo.name,
            accessToken = token,
        )
    }

    companion object {
        private const val SETTINGS_CLIENT = "myjellyfin-sync"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
