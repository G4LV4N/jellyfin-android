package org.jellyfin.mobile.offline

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Normalized reading direction matching backend `BookReadingDirection`.
 */
@Serializable
enum class OfflineReadingDirection {
    STANDARD,
    RIGHT_TO_LEFT;

    companion object {
        fun fromJsonElement(element: JsonElement?): OfflineReadingDirection {
            val primitive = runCatching { element?.jsonPrimitive }.getOrNull() ?: return STANDARD
            primitive.intOrNull?.let { return if (it == 1) RIGHT_TO_LEFT else STANDARD }
            val text = primitive.content.trim().lowercase()
            return if (text == "righttoleft" || text == "right_to_left" || text == "rtl") {
                RIGHT_TO_LEFT
            } else {
                STANDARD
            }
        }
    }
}

@Serializable
data class OfflineComicPage(
    val index: Int,
    val fileName: String,
    val localFile: String,
    val width: Int = 0,
    val height: Int = 0,
    val contentType: String = "image/jpeg",
    val sizeBytes: Long = 0L,
)

@Serializable
data class OfflineComicManifest(
    val itemId: String,
    val title: String,
    val seriesName: String? = null,
    val pageCount: Int,
    val readingDirection: OfflineReadingDirection = OfflineReadingDirection.STANDARD,
    val isManga: Boolean = false,
    val numberText: String? = null,
    val volume: Int? = null,
    val storyArc: String? = null,
    val imprint: String? = null,
    val ageRating: String? = null,
    val pages: List<OfflineComicPage> = emptyList(),
)

/**
 * Parsed response from Jellyfin's `GET /Books/{itemId}/Pages` endpoint.
 */
data class RemoteBookPagesPayload(
    val itemId: String,
    val pageCount: Int,
    val readingDirection: OfflineReadingDirection,
    val isManga: Boolean,
    val pages: List<OfflineComicPage>,
)

/**
 * Tolerant JSON parser that accepts both PascalCase (Jellyfin 12 default) and camelCase payloads.
 */
object ComicManifestParser {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    fun parsePagesResponse(rawJson: String, fallbackItemId: String): RemoteBookPagesPayload? {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val itemId = root.stringIgnoreCase("itemId") ?: fallbackItemId
        val readingDirection = OfflineReadingDirection.fromJsonElement(root.getIgnoreCase("readingDirection"))
        val isManga = root.booleanIgnoreCase("isManga") ?: (readingDirection == OfflineReadingDirection.RIGHT_TO_LEFT)
        val pagesElement = root.getIgnoreCase("pages")?.let { runCatching { it.jsonArray }.getOrNull() }
        val pages = pagesElement?.mapIndexed { pos, el ->
            val obj = el.jsonObject
            val index = obj.intIgnoreCase("index") ?: pos
            val fileName = obj.stringIgnoreCase("fileName") ?: OfflineBookHelper.pageFileName(index)
            val contentType = obj.stringIgnoreCase("contentType") ?: "image/jpeg"
            OfflineComicPage(
                index = index,
                fileName = fileName,
                localFile = OfflineBookHelper.pageFileName(index, "jpg"),
                width = obj.intIgnoreCase("width") ?: 0,
                height = obj.intIgnoreCase("height") ?: 0,
                contentType = contentType,
                sizeBytes = obj.longIgnoreCase("sizeBytes") ?: 0L,
            )
        }.orEmpty()

        val pageCount = root.intIgnoreCase("pageCount") ?: pages.size
        if (pageCount <= 0 || pages.isEmpty()) return null

        return RemoteBookPagesPayload(
            itemId = itemId,
            pageCount = pageCount,
            readingDirection = readingDirection,
            isManga = isManga,
            pages = pages.sortedBy { it.index },
        )
    }

    fun parseExtendedMetadata(rawJson: String): JsonObject? =
        runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()

    fun parseSeriesItemIds(rawJson: String, unreadOnly: Boolean): List<String> {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
        val items = root.getIgnoreCase("items")?.let { runCatching { it.jsonArray }.getOrNull() } ?: return emptyList()
        return items.mapNotNull { element ->
            val obj = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
            val isRead = obj.booleanIgnoreCase("isRead") ?: obj.booleanIgnoreCase("played") ?: false
            if (unreadOnly && isRead) return@mapNotNull null
            obj.stringIgnoreCase("id") ?: obj.stringIgnoreCase("itemId")
        }
    }

    fun encodeManifest(manifest: OfflineComicManifest): String =
        json.encodeToString(OfflineComicManifest.serializer(), manifest)

    fun decodeManifest(rawJson: String): OfflineComicManifest? =
        runCatching { json.decodeFromString(OfflineComicManifest.serializer(), rawJson) }.getOrNull()

    fun JsonObject.getIgnoreCase(name: String): JsonElement? =
        entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun JsonObject.stringIgnoreCase(name: String): String? =
        runCatching { getIgnoreCase(name)?.jsonPrimitive?.content }.getOrNull()?.takeIf { it.isNotBlank() }

    fun JsonObject.intIgnoreCase(name: String): Int? =
        runCatching { getIgnoreCase(name)?.jsonPrimitive?.intOrNull }.getOrNull()

    fun JsonObject.longIgnoreCase(name: String): Long? =
        runCatching { getIgnoreCase(name)?.jsonPrimitive?.longOrNull }.getOrNull()

    fun JsonObject.booleanIgnoreCase(name: String): Boolean? =
        runCatching { getIgnoreCase(name)?.jsonPrimitive?.booleanOrNull }.getOrNull()
}
