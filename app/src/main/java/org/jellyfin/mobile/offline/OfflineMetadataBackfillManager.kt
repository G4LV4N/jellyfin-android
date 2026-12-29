package org.jellyfin.mobile.offline

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.dao.OfflineHomeSnapshotDao
import org.jellyfin.mobile.data.dao.OfflineMetadataDao
import org.jellyfin.mobile.data.dao.UserDao
import org.jellyfin.mobile.data.entity.OfflineHomeSnapshotEntity
import org.jellyfin.mobile.data.entity.OfflineMetadataEntity
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import timber.log.Timber
import java.util.UUID

@Serializable
data class CachedLibraryView(
    val id: String,
    val name: String,
    val collectionType: String? = null,
    val sortOrder: Int = 0,
    val hidden: Boolean = false,
)

@Serializable
data class CachedHomeSection(
    val id: String,
    val kind: String,
    val title: String,
    val enabled: Boolean = true,
    val libraryId: String? = null,
    val limit: Int = 16,
)

/**
 * Syncs exact top-level server library names (`UserViews`), Emby-style `/HomeLayout`
 * snapshots, and backfills already-downloaded items via `/Items/{id}/Ancestors` so
 * existing downloads (like manga) automatically move out of fallback categories like
 * "Comics & Manga" into their real server library name (e.g., "Manga").
 */
class OfflineMetadataBackfillManager(
    private val downloadDao: DownloadDao,
    private val metadataDao: OfflineMetadataDao,
    private val snapshotDao: OfflineHomeSnapshotDao,
    private val apiClientController: ApiClientController,
    private val okHttpClient: OkHttpClient,
) : KoinComponent {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun syncLibraryAndHomeSnapshot(serverId: Long, userId: Long): Int = withContext(Dispatchers.IO) {
        val api = runCatching { apiClientController.getApiClient(serverId, userId) }.getOrNull() ?: return@withContext 0
        val baseUrl = api.baseUrl?.trimEnd('/') ?: return@withContext 0
        val userGuid = get<UserDao>().getUser(userId)?.userId ?: return@withContext 0
        val authHeader = buildAuthHeader(api) ?: return@withContext 0

        val views = fetchUserViews(baseUrl, userGuid, authHeader)
        val (sections, hiddenViewIds) = fetchHomeLayout(baseUrl, authHeader)

        val enrichedViews = views.map { view ->
            view.copy(hidden = view.id.normalizeUuid() in hiddenViewIds)
        }

        if (enrichedViews.isNotEmpty() || sections.isNotEmpty()) {
            snapshotDao.upsert(
                OfflineHomeSnapshotEntity(
                    serverUserKey = "$serverId:$userId",
                    serverId = serverId,
                    userId = userId,
                    viewsJson = json.encodeToString(enrichedViews),
                    sectionsJson = json.encodeToString(sections),
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }

        val viewById = enrichedViews.associateBy { it.id.normalizeUuid() }
        val downloads = downloadDao.getAllDownloads().first().filter { it.serverId == serverId }
        var updatedCount = 0

        for (download in downloads) {
            val existing = metadataDao.getByItemId(download.itemId)
            val resolvedLibrary = runCatching {
                resolveLibraryForItem(baseUrl, download.itemId, authHeader, viewById)
            }.getOrNull()

            val detailMeta = runCatching {
                fetchItemDetailFields(baseUrl, userGuid, download.itemId, authHeader)
            }.getOrNull()

            val base = existing ?: OfflineLibraryOrganizer.fromBaseItemDto(download.item)
            val nextLibraryId = resolvedLibrary?.id ?: base.libraryId
            val nextLibraryName = resolvedLibrary?.name ?: base.libraryName
            val nextCollectionType = resolvedLibrary?.collectionType ?: base.libraryCollectionType
            val nextSortOrder = resolvedLibrary?.sortOrder ?: base.librarySortOrder

            val nextPremiere = detailMeta?.premiereDate ?: base.premiereDate
            val nextDateAdded = detailMeta?.dateAdded ?: base.dateAdded
            val nextTags = detailMeta?.tags?.takeIf { it.isNotEmpty() }?.let { json.encodeToString(it) } ?: base.tagsJson
            val nextFavorite = detailMeta?.isFavorite ?: base.isFavorite
            val nextSummary = detailMeta?.overview ?: base.summary
            val nextGenres = detailMeta?.genres?.takeIf { it.isNotEmpty() }?.let { json.encodeToString(it) } ?: base.genresJson

            val changed = existing == null ||
                existing.libraryName != nextLibraryName ||
                existing.libraryId != nextLibraryId ||
                existing.librarySortOrder != nextSortOrder ||
                existing.isFavorite != nextFavorite ||
                existing.premiereDate != nextPremiere

            if (changed) {
                metadataDao.upsert(
                    base.copy(
                        libraryCategory = nextLibraryName ?: base.libraryCategory,
                        libraryId = nextLibraryId,
                        libraryName = nextLibraryName,
                        libraryCollectionType = nextCollectionType,
                        librarySortOrder = nextSortOrder,
                        premiereDate = nextPremiere,
                        dateAdded = nextDateAdded,
                        tagsJson = nextTags,
                        genresJson = nextGenres,
                        summary = nextSummary,
                        isFavorite = nextFavorite,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                updatedCount++
            }
        }

        updatedCount
    }

    suspend fun backfillSingleItem(api: ApiClient, item: org.jellyfin.sdk.model.api.BaseItemDto, userEntityId: Long? = null): OfflineMetadataEntity =
        withContext(Dispatchers.IO) {
            val base = OfflineLibraryOrganizer.fromBaseItemDto(item)
            val baseUrl = api.baseUrl?.trimEnd('/') ?: return@withContext base
            val userGuid = userEntityId?.let { get<UserDao>().getUser(it)?.userId } ?: return@withContext base
            val authHeader = buildAuthHeader(api) ?: return@withContext base

            val views = runCatching { fetchUserViews(baseUrl, userGuid, authHeader) }.getOrDefault(emptyList())
            val viewById = views.associateBy { it.id.normalizeUuid() }
            val resolved = runCatching { resolveLibraryForItem(baseUrl, item.id, authHeader, viewById) }.getOrNull()

            if (resolved != null) {
                base.copy(
                    libraryCategory = resolved.name,
                    libraryId = resolved.id,
                    libraryName = resolved.name,
                    libraryCollectionType = resolved.collectionType,
                    librarySortOrder = resolved.sortOrder,
                )
            } else {
                base
            }
        }

    private fun fetchUserViews(baseUrl: String, userGuid: UUID, authHeader: String): List<CachedLibraryView> {
        val request = Request.Builder()
            .url("$baseUrl/Users/$userGuid/Views")
            .header("Authorization", authHeader)
            .get()
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            val body = response.body?.string().orEmpty()
            val items = runCatching {
                json.parseToJsonElement(body).jsonObject["Items"]?.jsonArray
            }.getOrNull() ?: return emptyList()

            return items.mapIndexedNotNull { index, el ->
                val obj = el.jsonObject
                val id = obj["Id"]?.jsonPrimitive?.contentOrNull ?: return@mapIndexedNotNull null
                val name = obj["Name"]?.jsonPrimitive?.contentOrNull ?: return@mapIndexedNotNull null
                val collectionType = obj["CollectionType"]?.jsonPrimitive?.contentOrNull
                CachedLibraryView(
                    id = id,
                    name = name,
                    collectionType = collectionType,
                    sortOrder = index,
                )
            }
        }
    }

    private fun fetchHomeLayout(baseUrl: String, authHeader: String): Pair<List<CachedHomeSection>, Set<String>> {
        val request = Request.Builder()
            .url("$baseUrl/HomeLayout")
            .header("Authorization", authHeader)
            .get()
            .build()

        return runCatching {
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use emptyList<CachedHomeSection>() to emptySet<String>()
                val body = response.body?.string().orEmpty()
                val root = json.parseToJsonElement(body).jsonObject

                val hiddenIds = mutableSetOf<String>()
                root["MyMediaFolders"]?.jsonArray?.forEach { el ->
                    val obj = el.jsonObject
                    val id = obj["Id"]?.jsonPrimitive?.contentOrNull ?: obj["LibraryId"]?.jsonPrimitive?.contentOrNull
                    val visible = obj["Visible"]?.jsonPrimitive?.booleanOrNull
                        ?: obj["IsVisible"]?.jsonPrimitive?.booleanOrNull
                        ?: true
                    if (id != null && !visible) {
                        hiddenIds.add(id.normalizeUuid())
                    }
                }
                root["HiddenLibraryIds"]?.jsonArray?.forEach { el ->
                    el.jsonPrimitive.contentOrNull?.let { hiddenIds.add(it.normalizeUuid()) }
                }

                val sections = root["Sections"]?.jsonArray?.mapNotNull { el ->
                    val obj = el.jsonObject
                    val id = obj["Id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val kind = obj["Kind"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val title = obj["Title"]?.jsonPrimitive?.contentOrNull ?: kind
                    val enabled = obj["Enabled"]?.jsonPrimitive?.booleanOrNull ?: true
                    val libraryId = obj["LibraryId"]?.jsonPrimitive?.contentOrNull
                    val limit = obj["Limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 16
                    CachedHomeSection(id, kind, title, enabled, libraryId, limit)
                }.orEmpty()

                sections to hiddenIds
            }
        }.onFailure {
            Timber.d(it, "Optional /HomeLayout snapshot skipped")
        }.getOrDefault(emptyList<CachedHomeSection>() to emptySet())
    }

    private fun resolveLibraryForItem(
        baseUrl: String,
        itemId: UUID,
        authHeader: String,
        viewById: Map<String, CachedLibraryView>,
    ): CachedLibraryView? {
        if (viewById.isEmpty()) return null
        val request = Request.Builder()
            .url("$baseUrl/Items/$itemId/Ancestors")
            .header("Authorization", authHeader)
            .get()
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string().orEmpty()
            val ancestors = runCatching { json.parseToJsonElement(body).jsonArray }.getOrNull() ?: return null
            for (el in ancestors) {
                val obj = el.jsonObject
                val ancId = obj["Id"]?.jsonPrimitive?.contentOrNull?.normalizeUuid() ?: continue
                val matched = viewById[ancId]
                if (matched != null) return matched
            }
        }
        return null
    }

    private data class ItemDetailMeta(
        val premiereDate: String?,
        val dateAdded: String?,
        val tags: List<String>,
        val genres: List<String>,
        val overview: String?,
        val isFavorite: Boolean?,
    )

    private fun fetchItemDetailFields(
        baseUrl: String,
        userGuid: UUID,
        itemId: UUID,
        authHeader: String,
    ): ItemDetailMeta? {
        val request = Request.Builder()
            .url("$baseUrl/Users/$userGuid/Items/$itemId")
            .header("Authorization", authHeader)
            .get()
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string().orEmpty()
            val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
            val userData = obj["UserData"]?.jsonObject
            return ItemDetailMeta(
                premiereDate = obj["PremiereDate"]?.jsonPrimitive?.contentOrNull,
                dateAdded = obj["DateCreated"]?.jsonPrimitive?.contentOrNull,
                tags = obj["Tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                genres = obj["Genres"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                overview = obj["Overview"]?.jsonPrimitive?.contentOrNull,
                isFavorite = userData?.get("IsFavorite")?.jsonPrimitive?.booleanOrNull,
            )
        }
    }

    private fun buildAuthHeader(api: ApiClient): String? {
        val token = api.accessToken ?: return null
        return AuthorizationHeaderBuilder.buildHeader(
            clientName = api.clientInfo.name,
            clientVersion = api.clientInfo.version,
            deviceId = api.deviceInfo.id,
            deviceName = api.deviceInfo.name,
            accessToken = token,
        )
    }

    private fun String.normalizeUuid(): String = replace("-", "").lowercase()
}
